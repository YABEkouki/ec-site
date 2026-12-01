package com.example.ecsite.controller;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.example.ecsite.dto.AdminActionRequiredOrderDto;
import com.example.ecsite.entity.AdminAccount;
import com.example.ecsite.entity.Order;
import com.example.ecsite.entity.OrderAssigneeHistory;
import com.example.ecsite.entity.OrderContentChangeHistory;
import com.example.ecsite.entity.OrderHandlingStatus;
import com.example.ecsite.entity.OrderHandlingStatusHistory;
import com.example.ecsite.entity.OrderNote;
import com.example.ecsite.entity.OrderShippingAddressHistory;
import com.example.ecsite.entity.OrderStatus;
import com.example.ecsite.entity.OrderStatusHistory;
import com.example.ecsite.exception.InvalidOrderStatusException;
import com.example.ecsite.form.ActionRequiredOrderSort;
import com.example.ecsite.form.AdminActionRequiredOrderSearchForm;
import com.example.ecsite.form.AdminOrderAssigneeFilter;
import com.example.ecsite.form.AdminOrderHandlingStatusForm;
import com.example.ecsite.form.AdminOrderNoteForm;
import com.example.ecsite.form.AdminOrderSearchForm;
import com.example.ecsite.form.AdminOrderStatusChangeForm;
import com.example.ecsite.payment.CancellationResult;
import com.example.ecsite.payment.CancellationResultStatus;
import com.example.ecsite.payment.PaymentGatewayException;
import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.service.AdminAccountService;
import com.example.ecsite.service.OrderAssigneeHistoryService;
import com.example.ecsite.service.OrderContentChangeHistoryService;
import com.example.ecsite.service.OrderCsvService;
import com.example.ecsite.service.OrderHandlingStatusHistoryService;
import com.example.ecsite.service.OrderNoteService;
import com.example.ecsite.service.OrderService;
import com.example.ecsite.service.OrderShippingAddressHistoryService;
import com.example.ecsite.service.OrderStatusHistoryService;
import com.example.ecsite.service.payment.AdminPaymentCancellationService;
import com.example.ecsite.service.payment.PaymentCaptureService;
import com.example.ecsite.service.payment.PaymentService;

@ExtendWith(MockitoExtension.class)
class AdminOrderControllerTest {

    @Mock
    private OrderService orderService;

    @Mock
    private Model model;

    @Mock
    private OrderCsvService orderCsvService;

    @Mock
    private OrderStatusHistoryService orderStatusHistoryService;

    @Mock
    private OrderNoteService orderNoteService;

    @Mock
    private AdminUserDetails loginUser;

    @Mock
    private OrderHandlingStatusHistoryService orderHandlingStatusHistoryService;

    @Mock
    private OrderShippingAddressHistoryService orderShippingAddressHistoryService;

    @Mock
    private AdminAccountService adminAccountService;

    @Mock
    private OrderAssigneeHistoryService orderAssigneeHistoryService;

    @Mock
    private OrderContentChangeHistoryService orderContentChangeHistoryService;

    @Mock
    private PaymentService paymentService;

    @Mock
    private PaymentCaptureService paymentCaptureService;

    @Mock
    private AdminPaymentCancellationService adminPaymentCancellationService;

    @Mock private OrderPaymentViewReadService paymentViewReader;
    private AdminOrderController adminOrderController;

    private static final Long ADMIN_ID = 20L;
    private static final String ADMIN_USERNAME = "admin";

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(paymentViewReader.read(org.mockito.ArgumentMatchers.any())).thenReturn(OrderPaymentViewFactory.unavailable());
        adminOrderController = new AdminOrderController(
                orderService,
                orderCsvService,
                orderStatusHistoryService,
                orderNoteService,
                orderHandlingStatusHistoryService,
                orderShippingAddressHistoryService,
                orderAssigneeHistoryService,
                orderContentChangeHistoryService,
                adminAccountService,
                paymentService,
                paymentCaptureService,
                adminPaymentCancellationService,
                new OrderShippingPreparationViewFactory(new com.example.ecsite.service.OrderModificationPolicy(),
                        java.time.Clock.system(java.time.ZoneId.of("Asia/Tokyo"))), paymentViewReader, mock(com.example.ecsite.service.orderchange.AdminOldCancelRecoveryViewService.class), mock(com.example.ecsite.service.orderchange.AdminOrderHoldViewService.class));
    }

    @Test
    void listDisplaysOrdersUsingSearchForm() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        AdminOrderSearchForm searchForm = new AdminOrderSearchForm();

        Order order = com.example.ecsite.support.TestOrders.accepted(
                10L,
                2000,
                LocalDateTime.of(2026, 9, 28, 10, 0),
                LocalDateTime.of(2026, 9, 28, 14, 0));
        Page<Order> orderPage = new PageImpl<>(List.of(order));

        when(orderService.searchOrders(
                searchForm,
                ADMIN_ID,
                0,
                10))
                .thenReturn(orderPage);

        AdminAccount enabledAdmin = new AdminAccount();
        enabledAdmin.setUsername("admin01");
        enabledAdmin.setEnabled(true);

        AdminAccount disabledAdmin = new AdminAccount();
        disabledAdmin.setUsername("admin02");
        disabledAdmin.setEnabled(false);

        List<AdminAccount> adminAccounts = List.of(
                enabledAdmin,
                disabledAdmin);

        when(adminAccountService.findAll())
                .thenReturn(adminAccounts);

        String viewName = adminOrderController.list(
                searchForm,
                loginUser,
                0,
                10,
                model);

        assertEquals(
                "admin/orders/list",
                viewName);

        verify(orderService).searchOrders(
                searchForm,
                ADMIN_ID,
                0,
                10);

        verify(model).addAttribute(
                "orders",
                orderPage.getContent());

        verify(model).addAttribute(
                "orderPage",
                orderPage);

        verify(model).addAttribute(
                "statuses",
                OrderStatus.values());

        verify(model).addAttribute(
                "handlingStatuses",
                OrderHandlingStatus.values());

        verify(model).addAttribute(
                "assigneeFilters",
                AdminOrderAssigneeFilter.values());

        verify(model).addAttribute(
                "adminAccounts",
                adminAccounts);

    }

    @Test
    void listFiltersOrdersByStatus() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        AdminOrderSearchForm searchForm = new AdminOrderSearchForm();
        searchForm.setStatus(OrderStatus.PAID);

        Order order = com.example.ecsite.support.TestOrders.accepted(
                10L,
                2000,
                LocalDateTime.of(2026, 9, 28, 10, 0),
                LocalDateTime.of(2026, 9, 28, 14, 0));
        Page<Order> orderPage = new PageImpl<>(List.of(order));

        when(orderService.searchOrders(
                searchForm,
                ADMIN_ID,
                0,
                10))
                .thenReturn(orderPage);

        String viewName = adminOrderController.list(
                searchForm,
                loginUser,
                0,
                10,
                model);

        assertEquals(
                "admin/orders/list",
                viewName);

        verify(orderService).searchOrders(
                searchForm,
                ADMIN_ID,
                0,
                10);

        verify(model).addAttribute(
                "statuses",
                OrderStatus.values());
    }

    @Test
    void detailDisplaysOrderWithItemsNotesAndHistories() {

        Long orderId = 1L;

        Order order = com.example.ecsite.support.TestOrders.accepted(
                10L,
                2000,
                LocalDateTime.of(2026, 9, 28, 10, 0),
                LocalDateTime.of(2026, 9, 28, 14, 0));
        OrderStatusHistory history = mock(OrderStatusHistory.class);
        OrderNote orderNote = mock(OrderNote.class);
        OrderHandlingStatusHistory handlingStatusHistory = mock(OrderHandlingStatusHistory.class);
        OrderShippingAddressHistory shippingAddressHistory = mock(OrderShippingAddressHistory.class);
        OrderAssigneeHistory assigneeHistory = mock(OrderAssigneeHistory.class);

        order.changeHandlingStatus(OrderHandlingStatus.IN_PROGRESS);

        List<OrderStatusHistory> statusHistories = List.of(history);
        List<OrderNote> orderNotes = List.of(orderNote);
        List<OrderHandlingStatusHistory> handlingStatusHistories = List.of(handlingStatusHistory);
        List<OrderShippingAddressHistory> shippingAddressHistories = List.of(shippingAddressHistory);
        List<OrderAssigneeHistory> assigneeHistories = List.of(assigneeHistory);

        when(orderService.findOrderWithItems(orderId))
                .thenReturn(order);

        when(orderStatusHistoryService.findByOrderId(orderId))
                .thenReturn(statusHistories);

        when(orderNoteService.findByOrderId(orderId))
                .thenReturn(orderNotes);

        when(orderHandlingStatusHistoryService.findByOrderId(orderId))
                .thenReturn(handlingStatusHistories);

        when(orderShippingAddressHistoryService.findByOrderId(orderId))
                .thenReturn(shippingAddressHistories);

        when(orderAssigneeHistoryService.findByOrderId(orderId))
                .thenReturn(assigneeHistories);

        AdminAccount assignableAdmin = new AdminAccount();
        assignableAdmin.setUsername("admin02");
        assignableAdmin.setEnabled(true);

        org.springframework.test.util.ReflectionTestUtils
                .setField(
                        assignableAdmin,
                        "id",
                        30L);

        when(adminAccountService.findAllEnabled())
                .thenReturn(List.of(assignableAdmin));

        String viewName = adminOrderController.detail(
                orderId,
                null,
                model);

        assertEquals(
                "admin/orders/detail",
                viewName);

        verify(orderService)
                .findOrderWithItems(orderId);

        verify(orderStatusHistoryService)
                .findByOrderId(orderId);

        verify(orderShippingAddressHistoryService)
                .findByOrderId(orderId);

        verify(model)
                .addAttribute(
                        "shippingAddressHistories",
                        shippingAddressHistories);

        verify(orderNoteService)
                .findByOrderId(orderId);

        verify(model)
                .addAttribute(
                        "order",
                        order);

        verify(model)
                .addAttribute(
                        "statusHistories",
                        statusHistories);

        verify(model)
                .addAttribute(
                        "orderNotes",
                        orderNotes);

        verify(model)
                .addAttribute(
                        org.mockito.ArgumentMatchers.eq("orderNoteForm"),
                        org.mockito.ArgumentMatchers.any(AdminOrderNoteForm.class));

        verify(model).addAttribute(
                "handlingStatuses",
                OrderHandlingStatus.values());

        verify(model).addAttribute(
                org.mockito.ArgumentMatchers.eq("handlingStatusForm"),
                org.mockito.ArgumentMatchers.argThat(
                        form -> form instanceof AdminOrderHandlingStatusForm
                                && ((AdminOrderHandlingStatusForm) form)
                                        .getHandlingStatus() == OrderHandlingStatus.IN_PROGRESS
                                && ((AdminOrderHandlingStatusForm) form)
                                        .getAssignedAdminAccountId() == null));
        verify(model)
                .addAttribute(
                        "handlingStatusHistories",
                        handlingStatusHistories);

        verify(orderAssigneeHistoryService)
                .findByOrderId(orderId);

        verify(model)
                .addAttribute(
                        "assigneeHistories",
                        assigneeHistories);

        verify(model)
                .addAttribute(
                        "assignableAdmins",
                        List.of(assignableAdmin));

        verify(model)
                .addAttribute(
                        "returnUrl",
                        "/admin/orders");
    }

    @Test
    void contentChangeHistoryDisplaysHistories() {

        Long orderId = 1L;

        String returnUrl = "/admin/orders?status=ORDERED&page=1&size=10";

        Order order = com.example.ecsite.support.TestOrders.accepted(
                10L,
                4000,
                LocalDateTime.of(2026, 9, 30, 10, 0),
                LocalDateTime.of(2026, 9, 30, 14, 0));

        OrderContentChangeHistory history = mock(OrderContentChangeHistory.class);

        List<OrderContentChangeHistory> histories = List.of(history);

        when(orderService.findOrderWithItems(orderId))
                .thenReturn(order);

        when(orderContentChangeHistoryService.findByOrderId(
                orderId))
                .thenReturn(histories);

        String viewName = adminOrderController.contentChangeHistory(
                orderId,
                returnUrl,
                model);

        assertEquals(
                "admin/orders/content-change-history",
                viewName);

        verify(orderService)
                .findOrderWithItems(orderId);

        verify(orderContentChangeHistoryService)
                .findByOrderId(orderId);

        verify(model)
                .addAttribute(
                        "order",
                        order);

        verify(model)
                .addAttribute(
                        "contentChangeHistories",
                        histories);

        verify(model)
                .addAttribute(
                        "returnUrl",
                        returnUrl);
    }

    @Test
    void contentChangeHistoryUsesDefaultReturnUrlWhenReturnUrlIsInvalid() {

        Long orderId = 1L;

        Order order = com.example.ecsite.support.TestOrders.accepted(
                10L,
                4000,
                LocalDateTime.of(2026, 9, 30, 10, 0),
                LocalDateTime.of(2026, 9, 30, 14, 0));

        when(orderService.findOrderWithItems(orderId))
                .thenReturn(order);

        when(orderContentChangeHistoryService.findByOrderId(
                orderId))
                .thenReturn(List.of());

        String viewName = adminOrderController.contentChangeHistory(
                orderId,
                "https://example.com/",
                model);

        assertEquals(
                "admin/orders/content-change-history",
                viewName);

        verify(model)
                .addAttribute(
                        "returnUrl",
                        "/admin/orders");
    }

    @Test
    void markAsShippedChangesOrderStatusAndRedirectsToDetail() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        when(loginUser.getUsername())
                .thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();

        BindingResult bindingResult = mock(BindingResult.class);

        String viewName = adminOrderController.markAsShipped(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(orderService)
                .markAsShipped(
                        orderId,
                        ADMIN_ID,
                        ADMIN_USERNAME,
                        null);

        verify(redirectAttributes)
                .addFlashAttribute(
                        "successMessage",
                        "注文を発送済みに変更しました。");
    }

    @Test
    void cancelCancelsOrderAndRedirectsToDetail() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        when(loginUser.getUsername())
                .thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();

        BindingResult bindingResult = mock(BindingResult.class);

        when(adminPaymentCancellationService.cancel(orderId, ADMIN_ID, ADMIN_USERNAME, null))
                .thenReturn(new CancellationResult(CancellationResultStatus.CANCELLED, null));

        String viewName = adminOrderController.cancel(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(adminPaymentCancellationService)
                .cancel(
                        orderId,
                        ADMIN_ID,
                        ADMIN_USERNAME,
                        null);

        verify(redirectAttributes)
                .addFlashAttribute(
                        "successMessage",
                        "注文をキャンセルしました。");
    }

    @Test
    void markAsPaidPassesInternalNoteToOrderService() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        when(loginUser.getUsername())
                .thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();
        form.setInternalNote("入金を確認したため");

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        BindingResult bindingResult = mock(BindingResult.class);

        String viewName = adminOrderController.markAsPaid(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(orderService)
                .markAsPaid(
                        orderId,
                        ADMIN_ID,
                        ADMIN_USERNAME,
                        "入金を確認したため");

        verify(redirectAttributes)
                .addFlashAttribute(
                        "successMessage",
                        "注文を支払済みに変更しました。");
    }

    @Test
    void markAsPaidDisplaysErrorWhenStatusIsInvalid() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        when(loginUser.getUsername())
                .thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();

        BindingResult bindingResult = mock(BindingResult.class);

        InvalidOrderStatusException exception = new InvalidOrderStatusException(
                "注文受付中の注文だけを支払済みに変更できます。");

        doThrow(exception)
                .when(orderService)
                .markAsPaid(
                        orderId,
                        ADMIN_ID,
                        ADMIN_USERNAME,
                        null);

        String viewName = adminOrderController.markAsPaid(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(redirectAttributes)
                .addFlashAttribute(
                        "errorMessage",
                        exception.getMessage());
    }

    @Test
    void markAsPaidRejectsAuthorizedCardPayment() {

        Long orderId = 1L;

        when(paymentService.hasAuthorizedCardPayment(orderId))
                .thenReturn(true);

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();

        form.setInternalNote("入金確認");

        BindingResult bindingResult = mock(BindingResult.class);

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        String viewName = adminOrderController.markAsPaid(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(orderService, never())
                .markAsPaid(
                        any(),
                        any(),
                        any(),
                        any());

        verify(redirectAttributes)
                .addFlashAttribute(
                        "errorMessage",
                        "カード与信済みの注文は、発送準備後に発送・売上確定操作を実行してください。");
    }

    @Test
    void markAsShippedDisplaysErrorWhenStatusIsInvalid() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        when(loginUser.getUsername())
                .thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();

        BindingResult bindingResult = mock(BindingResult.class);

        InvalidOrderStatusException exception = new InvalidOrderStatusException(
                "支払済みの注文だけを発送済みに変更できます。");

        doThrow(exception)
                .when(orderService)
                .markAsShipped(
                        orderId,
                        ADMIN_ID,
                        ADMIN_USERNAME,
                        null);

        String viewName = adminOrderController.markAsShipped(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(redirectAttributes)
                .addFlashAttribute(
                        "errorMessage",
                        exception.getMessage());
    }

    @Test
    void cancelDisplaysErrorWhenStatusIsInvalid() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        when(loginUser.getUsername())
                .thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();

        BindingResult bindingResult = mock(BindingResult.class);

        InvalidOrderStatusException exception = new InvalidOrderStatusException(
                "注文受付中の注文だけをキャンセルできます。");

        doThrow(exception)
                .when(adminPaymentCancellationService)
                .cancel(
                        orderId,
                        ADMIN_ID,
                        ADMIN_USERNAME,
                        null);

        String viewName = adminOrderController.cancel(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(redirectAttributes)
                .addFlashAttribute(
                        "errorMessage",
                        exception.getMessage());
    }

    @Test
    void listSanitizesPageAndSize() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        AdminOrderSearchForm searchForm = new AdminOrderSearchForm();

        Page<Order> orderPage = new PageImpl<>(List.of());

        when(orderService.searchOrders(
                searchForm,
                ADMIN_ID,
                0,
                100))
                .thenReturn(orderPage);

        String viewName = adminOrderController.list(
                searchForm,
                loginUser,
                -1,
                999,
                model);

        assertEquals(
                "admin/orders/list",
                viewName);

        verify(orderService).searchOrders(
                searchForm,
                ADMIN_ID,
                0,
                100);
    }

    @Test
    void csvExportsAllOrdersMatchingSearchConditions() {

        AdminOrderSearchForm searchForm = new AdminOrderSearchForm();

        searchForm.setUserId(10L);
        searchForm.setStatus(OrderStatus.PAID);

        Order firstOrder = com.example.ecsite.support.TestOrders.accepted(
                10L,
                1000,
                LocalDateTime.of(2026, 9, 28, 10, 0),
                LocalDateTime.of(2026, 9, 28, 14, 0));
        Order secondOrder = com.example.ecsite.support.TestOrders.accepted(
                10L,
                2000,
                LocalDateTime.of(2026, 9, 28, 10, 0),
                LocalDateTime.of(2026, 9, 28, 14, 0));

        List<Order> orders = List.of(firstOrder, secondOrder);

        byte[] csvBytes = "csv-data".getBytes(
                StandardCharsets.UTF_8);

        when(orderService.searchAllOrders(
                searchForm,
                ADMIN_ID))
                .thenReturn(orders);

        when(orderCsvService.createCsv(orders))
                .thenReturn(csvBytes);

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        ResponseEntity<byte[]> response = adminOrderController.csv(searchForm, loginUser);

        assertEquals(
                HttpStatus.OK,
                response.getStatusCode());

        assertEquals(
                "text/csv;charset=UTF-8",
                response.getHeaders()
                        .getFirst(
                                HttpHeaders.CONTENT_TYPE));

        assertEquals(
                "attachment; filename=\"orders.csv\"",
                response.getHeaders()
                        .getFirst(
                                HttpHeaders.CONTENT_DISPOSITION));

        assertArrayEquals(
                csvBytes,
                response.getBody());

        verify(orderService)
                .searchAllOrders(
                        searchForm,
                        ADMIN_ID);

        verify(orderCsvService)
                .createCsv(orders);
    }

    @Test
    void markAsPaidDoesNotCallServiceWhenFormHasValidationErrors() {

        Long orderId = 1L;

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        BindingResult bindingResult = mock(BindingResult.class);

        when(bindingResult.hasErrors())
                .thenReturn(true);

        String viewName = adminOrderController.markAsPaid(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(orderService, org.mockito.Mockito.never())
                .markAsPaid(
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());

        verify(redirectAttributes)
                .addFlashAttribute(
                        "errorMessage",
                        "変更理由・備考は500文字以内で入力してください。");
    }

    @Test
    void markAsShippedDoesNotCallServiceWhenFormHasValidationErrors() {

        Long orderId = 1L;

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        BindingResult bindingResult = mock(BindingResult.class);

        when(bindingResult.hasErrors())
                .thenReturn(true);

        String viewName = adminOrderController.markAsShipped(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(orderService, org.mockito.Mockito.never())
                .markAsShipped(
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());

        verify(redirectAttributes)
                .addFlashAttribute(
                        "errorMessage",
                        "変更理由・備考は500文字以内で入力してください。");
    }

    @Test
    void cancelDoesNotCallServiceWhenFormHasValidationErrors() {

        Long orderId = 1L;

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        BindingResult bindingResult = mock(BindingResult.class);

        when(bindingResult.hasErrors())
                .thenReturn(true);

        String viewName = adminOrderController.cancel(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(orderService, org.mockito.Mockito.never())
                .cancelOrder(
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());

        verify(redirectAttributes)
                .addFlashAttribute(
                        "errorMessage",
                        "変更理由・備考は500文字以内で入力してください。");
    }

    @Test
    void addNoteRegistersOrderNoteAndRedirectsToDetail() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        when(loginUser.getUsername())
                .thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;

        AdminOrderNoteForm form = new AdminOrderNoteForm();
        form.setNote("配送前に住所確認");

        BindingResult bindingResult = mock(BindingResult.class);
        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        String viewName = adminOrderController.addNote(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(orderNoteService)
                .addNote(
                        orderId,
                        "配送前に住所確認",
                        ADMIN_ID,
                        ADMIN_USERNAME);

        verify(redirectAttributes)
                .addFlashAttribute(
                        "successMessage",
                        "注文メモを登録しました。");
    }

    @Test
    void addNoteDoesNotCallServiceWhenFormHasValidationErrors() {

        Long orderId = 1L;

        AdminOrderNoteForm form = new AdminOrderNoteForm();

        BindingResult bindingResult = mock(BindingResult.class);
        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        FieldError fieldError = new FieldError(
                "adminOrderNoteForm",
                "note",
                "メモを入力してください。");

        when(bindingResult.hasErrors())
                .thenReturn(true);

        when(bindingResult.getFieldError("note"))
                .thenReturn(fieldError);

        String viewName = adminOrderController.addNote(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(orderNoteService, org.mockito.Mockito.never())
                .addNote(
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());

        verify(redirectAttributes)
                .addFlashAttribute(
                        "errorMessage",
                        "メモを入力してください。");
    }

    @Test
    void changeHandlingStatusUpdatesStatusAndRedirectsToDetail() {

        Long orderId = 1L;
        Long adminId = 20L;
        String adminUsername = "admin";
        Long assignedAdminId = 30L;

        AdminOrderHandlingStatusForm form = new AdminOrderHandlingStatusForm();

        form.setHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);

        form.setAssignedAdminAccountId(assignedAdminId);

        BindingResult bindingResult = mock(BindingResult.class);

        AdminUserDetails loginUser = mock(AdminUserDetails.class);

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        when(loginUser.getId())
                .thenReturn(adminId);

        when(loginUser.getUsername())
                .thenReturn(adminUsername);

        when(orderService.changeHandlingStatus(
                orderId,
                OrderHandlingStatus.NEEDS_ACTION,
                assignedAdminId,
                adminId,
                adminUsername))
                .thenReturn(true);

        String viewName = adminOrderController.changeHandlingStatus(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(orderService)
                .changeHandlingStatus(
                        orderId,
                        OrderHandlingStatus.NEEDS_ACTION,
                        assignedAdminId,
                        adminId,
                        adminUsername);

        verify(redirectAttributes)
                .addFlashAttribute(
                        "successMessage",
                        "対応状況・担当者を変更しました。");
    }

    @Test
    void changeHandlingStatusShowsMessageWhenStatusIsUnchanged() {

        Long orderId = 1L;
        Long adminId = 20L;
        String adminUsername = "admin";

        AdminOrderHandlingStatusForm form = new AdminOrderHandlingStatusForm();

        form.setHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        BindingResult bindingResult = mock(BindingResult.class);

        AdminUserDetails loginUser = mock(AdminUserDetails.class);

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        when(loginUser.getId())
                .thenReturn(adminId);

        when(loginUser.getUsername())
                .thenReturn(adminUsername);

        when(orderService.changeHandlingStatus(
                orderId,
                OrderHandlingStatus.NEEDS_ACTION,
                null,
                adminId,
                adminUsername))
                .thenReturn(false);

        String viewName = adminOrderController.changeHandlingStatus(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(redirectAttributes)
                .addFlashAttribute(
                        "successMessage",
                        "対応状況・担当者は変更されていません。");
    }

    @Test
    void actionRequiredOrdersDisplaysActionRequiredOrders() {

        AdminActionRequiredOrderSearchForm searchForm = new AdminActionRequiredOrderSearchForm();

        AdminUserDetails loginUser = mock(AdminUserDetails.class);

        when(loginUser.getId())
                .thenReturn(20L);

        Order order = com.example.ecsite.support.TestOrders.accepted(
                10L,
                1000,
                LocalDateTime.of(2026, 9, 28, 10, 0),
                LocalDateTime.of(2026, 9, 28, 14, 0));

        AdminActionRequiredOrderDto dto = new AdminActionRequiredOrderDto(
                order,
                null,
                null);

        Page<AdminActionRequiredOrderDto> orderPage = new PageImpl<>(List.of(dto));

        AdminAccount enabledAdmin = new AdminAccount();
        enabledAdmin.setUsername("admin01");
        enabledAdmin.setEnabled(true);

        AdminAccount disabledAdmin = new AdminAccount();
        disabledAdmin.setUsername("admin02");
        disabledAdmin.setEnabled(false);

        when(orderService.searchActionRequiredOrderDetails(
                searchForm,
                20L,
                0,
                10))
                .thenReturn(orderPage);

        when(adminAccountService.findAll())
                .thenReturn(List.of(
                        enabledAdmin,
                        disabledAdmin));

        String viewName = adminOrderController.actionRequiredOrders(
                searchForm,
                0,
                10,
                loginUser,
                model);

        assertEquals(
                "admin/orders/action-required",
                viewName);

        verify(orderService)
                .searchActionRequiredOrderDetails(
                        searchForm,
                        20L,
                        0,
                        10);

        verify(model).addAttribute(
                "orders",
                orderPage.getContent());

        verify(model).addAttribute(
                "orderPage",
                orderPage);

        verify(model).addAttribute(
                "statuses",
                OrderStatus.values());

        verify(model).addAttribute(
                "handlingStatuses",
                List.of(
                        OrderHandlingStatus.NEEDS_ACTION,
                        OrderHandlingStatus.IN_PROGRESS));

        verify(model).addAttribute(
                "actionRequiredOrderSorts",
                ActionRequiredOrderSort.values());

        verify(model).addAttribute(
                "assigneeFilters",
                AdminOrderAssigneeFilter.values());

        verify(model).addAttribute(
                "adminAccounts",
                List.of(
                        enabledAdmin,
                        disabledAdmin));
    }

    @Test
    void actionRequiredOrdersSanitizesPageAndSize() {

        AdminActionRequiredOrderSearchForm searchForm = new AdminActionRequiredOrderSearchForm();

        AdminUserDetails loginUser = mock(AdminUserDetails.class);

        when(loginUser.getId())
                .thenReturn(20L);

        Page<AdminActionRequiredOrderDto> orderPage = new PageImpl<>(List.of());

        when(orderService.searchActionRequiredOrderDetails(
                searchForm,
                20L,
                0,
                100))
                .thenReturn(orderPage);

        when(adminAccountService.findAll())
                .thenReturn(List.of());

        String viewName = adminOrderController.actionRequiredOrders(
                searchForm,
                -1,
                999,
                loginUser,
                model);

        assertEquals(
                "admin/orders/action-required",
                viewName);

        verify(orderService)
                .searchActionRequiredOrderDetails(
                        searchForm,
                        20L,
                        0,
                        100);
    }

    @Test
    void changeHandlingStatusDisplaysErrorWhenAssigneeIsInvalid() {

        Long orderId = 1L;
        Long adminId = 20L;
        String adminUsername = "admin";
        Long assignedAdminId = 30L;

        AdminOrderHandlingStatusForm form = new AdminOrderHandlingStatusForm();

        form.setHandlingStatus(
                OrderHandlingStatus.RESOLVED);

        form.setAssignedAdminAccountId(
                assignedAdminId);

        BindingResult bindingResult = mock(BindingResult.class);

        AdminUserDetails loginUser = mock(AdminUserDetails.class);

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        when(loginUser.getId())
                .thenReturn(adminId);

        when(loginUser.getUsername())
                .thenReturn(adminUsername);

        IllegalArgumentException exception = new IllegalArgumentException(
                "担当管理者を設定できるのは要対応または対応中の注文のみです。");

        doThrow(exception)
                .when(orderService)
                .changeHandlingStatus(
                        orderId,
                        OrderHandlingStatus.RESOLVED,
                        assignedAdminId,
                        adminId,
                        adminUsername);

        String viewName = adminOrderController.changeHandlingStatus(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(redirectAttributes)
                .addFlashAttribute(
                        "errorMessage",
                        exception.getMessage());
    }

    @Test
    void myAssignedOrdersDisplaysLoggedInAdminsOrders() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        AdminActionRequiredOrderSearchForm searchForm = new AdminActionRequiredOrderSearchForm();

        Page<AdminActionRequiredOrderDto> orderPage = new PageImpl<>(List.of());

        when(orderService.searchMyAssignedOrderDetails(
                searchForm,
                ADMIN_ID,
                0,
                10))
                .thenReturn(orderPage);

        String viewName = adminOrderController.myAssignedOrders(
                searchForm,
                0,
                10,
                loginUser,
                model);

        assertEquals(
                "admin/orders/my-assigned",
                viewName);

        verify(orderService).searchMyAssignedOrderDetails(
                searchForm,
                ADMIN_ID,
                0,
                10);

        verify(model).addAttribute(
                "orders",
                orderPage.getContent());

        verify(model).addAttribute(
                "orderPage",
                orderPage);

        verify(model).addAttribute(
                "statuses",
                OrderStatus.values());

        verify(model).addAttribute(
                "handlingStatuses",
                List.of(
                        OrderHandlingStatus.NEEDS_ACTION,
                        OrderHandlingStatus.IN_PROGRESS));

        verify(model).addAttribute(
                "actionRequiredOrderSorts",
                ActionRequiredOrderSort.values());
    }

    @Test
    void myAssignedOrdersSanitizesPageAndSize() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        AdminActionRequiredOrderSearchForm searchForm = new AdminActionRequiredOrderSearchForm();

        Page<AdminActionRequiredOrderDto> orderPage = new PageImpl<>(List.of());

        when(orderService.searchMyAssignedOrderDetails(
                searchForm,
                ADMIN_ID,
                0,
                100))
                .thenReturn(orderPage);

        String viewName = adminOrderController.myAssignedOrders(
                searchForm,
                -1,
                999,
                loginUser,
                model);

        assertEquals(
                "admin/orders/my-assigned",
                viewName);

        verify(orderService).searchMyAssignedOrderDetails(
                searchForm,
                ADMIN_ID,
                0,
                100);
    }

    @Test
    void unassignedOrdersDisplaysUnassignedActionRequiredOrders() {

        AdminActionRequiredOrderSearchForm searchForm = new AdminActionRequiredOrderSearchForm();

        Page<AdminActionRequiredOrderDto> orderPage = new PageImpl<>(List.of());

        when(orderService.searchUnassignedOrderDetails(
                searchForm,
                0,
                10))
                .thenReturn(orderPage);

        String viewName = adminOrderController.unassignedOrders(
                searchForm,
                0,
                10,
                model);

        assertEquals(
                "admin/orders/unassigned",
                viewName);

        verify(orderService).searchUnassignedOrderDetails(
                searchForm,
                0,
                10);

        verify(model).addAttribute(
                "orderPage",
                orderPage);

        verify(model).addAttribute(
                "orders",
                orderPage.getContent());

        verify(model).addAttribute(
                "statuses",
                OrderStatus.values());

        verify(model).addAttribute(
                "handlingStatuses",
                List.of(
                        OrderHandlingStatus.NEEDS_ACTION,
                        OrderHandlingStatus.IN_PROGRESS));

        verify(model).addAttribute(
                "actionRequiredOrderSorts",
                ActionRequiredOrderSort.values());
    }

    @Test
    void unassignedOrdersSanitizesPageAndSize() {

        AdminActionRequiredOrderSearchForm searchForm = new AdminActionRequiredOrderSearchForm();

        Page<AdminActionRequiredOrderDto> orderPage = new PageImpl<>(List.of());

        when(orderService.searchUnassignedOrderDetails(
                searchForm,
                0,
                100))
                .thenReturn(orderPage);

        String viewName = adminOrderController.unassignedOrders(
                searchForm,
                -1,
                999,
                model);

        assertEquals(
                "admin/orders/unassigned",
                viewName);

        verify(orderService).searchUnassignedOrderDetails(
                searchForm,
                0,
                100);
    }

    @Test
    void listAddsReturnUrlToModel() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        AdminOrderSearchForm searchForm = new AdminOrderSearchForm();

        Page<Order> orderPage = new PageImpl<>(List.of());

        when(orderService.searchOrders(
                searchForm,
                ADMIN_ID,
                2,
                20))
                .thenReturn(orderPage);

        adminOrderController.list(
                searchForm,
                loginUser,
                2,
                20,
                model);

        verify(model).addAttribute(
                "returnUrl",
                "/admin/orders?assigneeFilter=ALL&page=2&size=20");
    }

    @Test
    void listAddsSearchConditionsToReturnUrl() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        AdminOrderSearchForm searchForm = new AdminOrderSearchForm();

        searchForm.setOrderId(100L);
        searchForm.setUserId(200L);
        searchForm.setStatus(OrderStatus.PAID);
        searchForm.setHandlingStatus(OrderHandlingStatus.IN_PROGRESS);
        searchForm.setAssigneeFilter(AdminOrderAssigneeFilter.SPECIFIC);
        searchForm.setAssignedAdminAccountId(30L);

        Page<Order> orderPage = new PageImpl<>(List.of());

        when(orderService.searchOrders(
                searchForm,
                ADMIN_ID,
                1,
                10))
                .thenReturn(orderPage);

        adminOrderController.list(
                searchForm,
                loginUser,
                1,
                10,
                model);

        verify(model).addAttribute(
                "returnUrl",
                "/admin/orders?orderId=100"
                        + "&userId=200"
                        + "&status=PAID"
                        + "&handlingStatus=IN_PROGRESS"
                        + "&assigneeFilter=SPECIFIC"
                        + "&assignedAdminAccountId=30"
                        + "&page=1"
                        + "&size=10");
    }

    @Test
    void markAsPaidPreservesReturnUrl() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        when(loginUser.getUsername())
                .thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();

        BindingResult bindingResult = mock(BindingResult.class);

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        String returnUrl = "/admin/orders?status=PAID&page=2&size=20";

        String viewName = adminOrderController.markAsPaid(
                orderId,
                form,
                bindingResult,
                returnUrl,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/1"
                        + "?returnUrl=%2Fadmin%2Forders%3Fstatus%3DPAID%26page%3D2%26size%3D20",
                viewName);

        verify(orderService)
                .markAsPaid(
                        orderId,
                        ADMIN_ID,
                        ADMIN_USERNAME,
                        null);
    }

    @Test
    void markAsShippedPreservesReturnUrl() {

        when(loginUser.getId()).thenReturn(ADMIN_ID);
        when(loginUser.getUsername()).thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;
        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();
        BindingResult bindingResult = mock(BindingResult.class);
        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        String returnUrl = "/admin/orders?status=PAID&page=2&size=20";

        String viewName = adminOrderController.markAsShipped(
                orderId,
                form,
                bindingResult,
                returnUrl,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/1"
                        + "?returnUrl=%2Fadmin%2Forders%3Fstatus%3DPAID%26page%3D2%26size%3D20",
                viewName);
    }

    @Test
    void cancelPreservesReturnUrl() {

        when(loginUser.getId()).thenReturn(ADMIN_ID);
        when(loginUser.getUsername()).thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;
        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();
        BindingResult bindingResult = mock(BindingResult.class);
        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        String returnUrl = "/admin/orders?page=3&size=10";

        when(adminPaymentCancellationService.cancel(orderId, ADMIN_ID, ADMIN_USERNAME, null))
                .thenReturn(new CancellationResult(CancellationResultStatus.CANCELLED, null));

        String viewName = adminOrderController.cancel(
                orderId,
                form,
                bindingResult,
                returnUrl,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/1"
                        + "?returnUrl=%2Fadmin%2Forders%3Fpage%3D3%26size%3D10",
                viewName);
    }

    @Test
    void addNotePreservesReturnUrl() {

        when(loginUser.getId()).thenReturn(ADMIN_ID);
        when(loginUser.getUsername()).thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;

        AdminOrderNoteForm form = new AdminOrderNoteForm();
        form.setNote("確認メモ");

        BindingResult bindingResult = mock(BindingResult.class);
        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        String returnUrl = "/admin/orders?handlingStatus=NEEDS_ACTION&page=1&size=10";

        String viewName = adminOrderController.addNote(
                orderId,
                form,
                bindingResult,
                returnUrl,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/1"
                        + "?returnUrl=%2Fadmin%2Forders%3FhandlingStatus%3DNEEDS_ACTION%26page%3D1%26size%3D10",
                viewName);
    }

    @Test
    void changeHandlingStatusPreservesReturnUrl() {

        Long orderId = 1L;

        AdminOrderHandlingStatusForm form = new AdminOrderHandlingStatusForm();

        form.setHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);

        BindingResult bindingResult = mock(BindingResult.class);
        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);

        when(loginUser.getId()).thenReturn(ADMIN_ID);
        when(loginUser.getUsername()).thenReturn(ADMIN_USERNAME);

        when(orderService.changeHandlingStatus(
                orderId,
                OrderHandlingStatus.NEEDS_ACTION,
                null,
                ADMIN_ID,
                ADMIN_USERNAME))
                .thenReturn(true);

        String returnUrl = "/admin/orders?assigneeFilter=ME&page=2&size=20";

        String viewName = adminOrderController.changeHandlingStatus(
                orderId,
                form,
                bindingResult,
                returnUrl,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/1"
                        + "?returnUrl=%2Fadmin%2Forders%3FassigneeFilter%3DME%26page%3D2%26size%3D20",
                viewName);
    }

    @Test
    void cancelAuthorizedCardPaymentUsesPaymentCancellationService() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        when(loginUser.getUsername())
                .thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();
        form.setInternalNote("管理者キャンセル");

        BindingResult bindingResult = mock(BindingResult.class);

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);


        CancellationResult result = new CancellationResult(
                CancellationResultStatus.CANCELLED,
                "provider-transaction-id");

        when(adminPaymentCancellationService.cancel(
                orderId,
                ADMIN_ID,
                ADMIN_USERNAME,
                "管理者キャンセル"))
                .thenReturn(result);

        String viewName = adminOrderController.cancel(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(adminPaymentCancellationService)
                .cancel(
                        orderId,
                        ADMIN_ID,
                        ADMIN_USERNAME,
                        "管理者キャンセル");

        verify(orderService, never())
                .cancelOrder(
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());

        verify(redirectAttributes)
                .addFlashAttribute(
                        "successMessage",
                        "決済与信を取り消し、注文をキャンセルしました。");
    }

    @Test
    void cancelAuthorizedCardPaymentDisplaysPendingMessageWhenCancellationIsPending() {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        when(loginUser.getUsername())
                .thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();
        form.setInternalNote("管理者キャンセル");

        BindingResult bindingResult = mock(BindingResult.class);

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);


        CancellationResult result = new CancellationResult(
                CancellationResultStatus.PENDING,
                "provider-transaction-id");

        when(adminPaymentCancellationService.cancel(
                orderId,
                ADMIN_ID,
                ADMIN_USERNAME,
                "管理者キャンセル"))
                .thenReturn(result);

        String viewName = adminOrderController.cancel(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(adminPaymentCancellationService)
                .cancel(
                        orderId,
                        ADMIN_ID,
                        ADMIN_USERNAME,
                        "管理者キャンセル");

        verify(orderService, never())
                .cancelOrder(
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());

        verify(redirectAttributes)
                .addFlashAttribute(
                        "errorMessage",
                        "決済取消結果を確認中です。"
                                + "注文はまだキャンセルしていません。");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void cancelAuthorizedCardPaymentDisplaysSafeGuidance(boolean safetyStop) {

        when(loginUser.getId())
                .thenReturn(ADMIN_ID);

        when(loginUser.getUsername())
                .thenReturn(ADMIN_USERNAME);

        Long orderId = 1L;

        AdminOrderStatusChangeForm form = new AdminOrderStatusChangeForm();
        form.setInternalNote("管理者キャンセル");

        BindingResult bindingResult = mock(BindingResult.class);

        RedirectAttributes redirectAttributes = mock(RedirectAttributes.class);


        when(adminPaymentCancellationService.cancel(
                orderId,
                ADMIN_ID,
                ADMIN_USERNAME,
                "管理者キャンセル"))
                .thenThrow(safetyStop ? new com.example.ecsite.service.payment.PaymentSafetyStopException(
                        com.example.ecsite.service.payment.PaymentSafetyStopException.Reason.PROVIDER_ID_MISSING,orderId)
                        : new PaymentGatewayException("PAY.JP cancellation failed"));

        String viewName = adminOrderController.cancel(
                orderId,
                form,
                bindingResult,
                null,
                loginUser,
                redirectAttributes);

        assertEquals(
                "redirect:/admin/orders/" + orderId
                        + "?returnUrl=%2Fadmin%2Forders",
                viewName);

        verify(adminPaymentCancellationService)
                .cancel(
                        orderId,
                        ADMIN_ID,
                        ADMIN_USERNAME,
                        "管理者キャンセル");

        verify(orderService, never())
                .cancelOrder(
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());

        verify(redirectAttributes)
                .addFlashAttribute(
                        org.mockito.ArgumentMatchers.eq("errorMessage"),
                        org.mockito.ArgumentMatchers.argThat(message -> ((String) message).contains("失敗確定ではありません") && ((String) message).contains("再送を停止") && ((String) message).contains("注文番号") && ((String) message).contains("決済不整合一覧")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void captureSafetyStopIsHandledBeforeGeneralStateError(boolean safetyStop) {
        when(loginUser.getId()).thenReturn(ADMIN_ID);when(loginUser.getUsername()).thenReturn(ADMIN_USERNAME);
        var form=new AdminOrderStatusChangeForm();var binding=mock(BindingResult.class);
        var attributes=new org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap();
        RuntimeException failure=safetyStop ? new com.example.ecsite.service.payment.PaymentSafetyStopException(
                com.example.ecsite.service.payment.PaymentSafetyStopException.Reason.RESULT_PERSISTENCE_UNKNOWN,1L)
                : new IllegalStateException("existing general validation");
        when(paymentCaptureService.captureForShipment(1L,ADMIN_ID,ADMIN_USERNAME,null)).thenThrow(failure);
        adminOrderController.captureAndShip(1L,form,binding,null,loginUser,attributes);
        String message=(String)attributes.getFlashAttributes().get("errorMessage");
        if(safetyStop) assertEquals("決済状態を安全に確認できないため、自動処理を停止しています。管理者による確認が必要です。",message);
        else assertEquals("発送・売上確定を実行できません。発送準備・注文状態・決済状況をご確認ください。",message);
    }
}
