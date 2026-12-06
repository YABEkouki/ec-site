package com.example.ecsite.controller;

import java.util.List;

import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

import com.example.ecsite.dto.ActionRequiredAgingSummary;
import com.example.ecsite.dto.AdminAssigneeActionRequiredSummary;
import com.example.ecsite.entity.OrderHandlingStatus;
import com.example.ecsite.entity.OrderStatus;
import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.service.AdminPaymentDiscrepancyService;
import com.example.ecsite.service.AdminOrderQueryService;
import com.example.ecsite.service.ProductService;

@WebMvcTest(AdminController.class)
class AdminControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AdminOrderQueryService orderQueries;

    @MockitoBean
    private ProductService productService;

    @MockitoBean
    private AdminPaymentDiscrepancyService adminPaymentDiscrepancyService;

    @MockitoBean
    private com.example.ecsite.service.orderchange.AdminOrderHoldViewService orderHoldViewService;

    @MockitoBean
    private com.example.ecsite.service.notification.AdminCustomerNotificationQueries customerNotifications;

    @MockitoBean
    private com.example.ecsite.service.payment.AdminAuthorizationExpiryQueries authorizationExpiries;

    @MockitoBean
    private com.example.ecsite.service.emergency.AdminEmergencyShippingQueries emergencyShippings;

    @MockitoBean
    private com.example.ecsite.service.unpaidclosure.AdminUnpaidOrderQueries unpaidOrders;

    @MockitoBean
    private com.example.ecsite.service.warehouse.WarehouseFileOutputStore warehouseFileOutputs;

    @Test
    void indexAddsOrderSummariesToModel() throws Exception {

        when(orderQueries.countOrdersByStatus(OrderStatus.ORDERED))
                .thenReturn(1L);
        when(orderQueries.countOrdersByStatus(OrderStatus.PAID))
                .thenReturn(2L);
        when(orderQueries.countOrdersByStatus(OrderStatus.SHIPPED))
                .thenReturn(3L);
        when(orderQueries.countOrdersByStatus(OrderStatus.CANCELLED))
                .thenReturn(4L);

        when(orderQueries.countOrdersByHandlingStatus(OrderHandlingStatus.NONE))
                .thenReturn(10L);
        when(orderQueries.countOrdersByHandlingStatus(OrderHandlingStatus.NEEDS_ACTION))
                .thenReturn(5L);
        when(orderQueries.countOrdersByHandlingStatus(OrderHandlingStatus.IN_PROGRESS))
                .thenReturn(3L);
        when(orderQueries.countOrdersByHandlingStatus(OrderHandlingStatus.RESOLVED))
                .thenReturn(8L);

        ActionRequiredAgingSummary agingSummary = new ActionRequiredAgingSummary(4L, 2L);

        when(orderQueries.getActionRequiredAgingSummary())
                .thenReturn(agingSummary);

        Long adminId = 20L;

        AdminUserDetails adminUser = new AdminUserDetails(
                adminId,
                "admin",
                "password",
                true,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

        ActionRequiredAgingSummary myAssignedAgingSummary = new ActionRequiredAgingSummary(
                3L,
                1L);

        when(orderQueries.getMyAssignedActionRequiredAgingSummary(
                adminId))
                .thenReturn(myAssignedAgingSummary);

        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                adminUser,
                adminUser.getPassword(),
                adminUser.getAuthorities());

        when(orderQueries.countMyAssignedActionRequiredOrders(adminId))
                .thenReturn(2L);

        when(orderQueries.countUnassignedActionRequiredOrders())
                .thenReturn(4L);

        ActionRequiredAgingSummary unassignedAgingSummary = new ActionRequiredAgingSummary(5L, 2L);

        when(orderQueries.getUnassignedActionRequiredAgingSummary())
                .thenReturn(unassignedAgingSummary);

        List<AdminAssigneeActionRequiredSummary> assigneeSummaries = List.of(
                new AdminAssigneeActionRequiredSummary(
                        10L,
                        "admin01",
                        true,
                        5L,
                        3L,
                        1L),
                new AdminAssigneeActionRequiredSummary(
                        20L,
                        "admin02",
                        false,
                        2L,
                        1L,
                        0L));

        when(orderQueries.getActionRequiredOrderCountsByAssignee())
                .thenReturn(assigneeSummaries);

        when(adminPaymentDiscrepancyService.countOpen())
                .thenReturn(1L);

        var holdSummary = new com.example.ecsite.service.orderchange.AdminOrderHoldViewService.Summary(3L, 1L, 2L);
        when(orderHoldViewService.summary())
                .thenReturn(holdSummary);

        mockMvc.perform(
                get("/admin").with(authentication(authentication)))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/index"))
                .andExpect(model().attribute("normalHandlingCount", 10L))
                .andExpect(model().attribute("needsActionCount", 5L))
                .andExpect(model().attribute("inProgressCount", 3L))
                .andExpect(model().attribute("resolvedCount", 8L))
                .andExpect(model().attribute("actionRequiredAgingSummary", agingSummary))
                .andExpect(model().attribute("myAssignedOrderCount", 2L))
                .andExpect(model().attribute("myAssignedActionRequiredAgingSummary", myAssignedAgingSummary))
                .andExpect(model().attribute("unassignedActionRequiredOrderCount", 4L))
                .andExpect(model().attribute("unassignedActionRequiredAgingSummary", unassignedAgingSummary))
                .andExpect(model().attribute("assigneeActionRequiredSummaries", assigneeSummaries))
                .andExpect(model().attribute("openPaymentDiscrepancyCount", 1L))
                .andExpect(model().attribute("orderHoldSummary", holdSummary));

        verify(orderQueries)
                .getMyAssignedActionRequiredAgingSummary(adminId);

        verify(orderQueries)
                .countUnassignedActionRequiredOrders();

        verify(orderQueries)
                .getUnassignedActionRequiredAgingSummary();

        verify(orderQueries)
                .getActionRequiredOrderCountsByAssignee();

        verify(adminPaymentDiscrepancyService)
                .countOpen();
    }

    @Test
    void indexStillRendersWhenOrderHoldSummaryIsUnavailable() throws Exception {
        var empty = new ActionRequiredAgingSummary(0L, 0L);
        when(orderQueries.getActionRequiredAgingSummary()).thenReturn(empty);
        when(orderQueries.getUnassignedActionRequiredAgingSummary()).thenReturn(empty);
        when(orderQueries.getMyAssignedActionRequiredAgingSummary(20L)).thenReturn(empty);
        when(orderHoldViewService.summary())
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("down"));
        AdminUserDetails adminUser = new AdminUserDetails(20L, "admin", "password", true,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

        mockMvc.perform(get("/admin").with(authentication(new UsernamePasswordAuthenticationToken(
                        adminUser, adminUser.getPassword(), adminUser.getAuthorities()))))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/index"))
                .andExpect(model().attribute("orderHoldSummary", (Object) null))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                        .string(org.hamcrest.Matchers.containsString("注文変更による出荷保留")));
    }

    /** Feature135-C1: card authorization expiry counts link to the order list filters; a failure only hides them. */
    @Test
    void indexShowsAuthorizationExpiryCountsWithFilterLinks() throws Exception {
        var empty = new ActionRequiredAgingSummary(0L, 0L);
        when(orderQueries.getActionRequiredAgingSummary()).thenReturn(empty);
        when(orderQueries.getUnassignedActionRequiredAgingSummary()).thenReturn(empty);
        when(orderQueries.getMyAssignedActionRequiredAgingSummary(20L)).thenReturn(empty);
        AdminUserDetails adminUser = new AdminUserDetails(20L, "admin", "password", true,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        var auth = authentication(new UsernamePasswordAuthenticationToken(adminUser, adminUser.getPassword(), adminUser.getAuthorities()));
        when(authorizationExpiries.summary()).thenReturn(
                new com.example.ecsite.service.payment.AdminAuthorizationExpiryQueries.Summary(3, 5, 1));
        String html = mockMvc.perform(get("/admin").with(auth)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        org.assertj.core.api.Assertions.assertThat(html).contains("カード与信期限切れ（未発送）", "カード与信期限切れ・24時間未満",
                "発送済み・売上未確定（与信取消）", "/admin/orders?authorizationExpiry=EXPIRED",
                "/admin/orders?authorizationExpiry=ATTENTION", "/admin/orders?authorizationExpiry=CAPTURE_CANCELED");
        org.assertj.core.api.Assertions.assertThat(html).containsPattern("action-required-danger\">3<")
                .containsPattern("action-required-warning\">5<").containsPattern("action-required-danger\">1<");

        when(authorizationExpiries.summary()).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("down"));
        mockMvc.perform(get("/admin").with(auth)).andExpect(status().isOk())
                .andExpect(model().attribute("authorizationExpirySummary", (Object) null));
    }

    /** Feature142-B: unpaid orders and stuck closures; a failure only hides them. */
    @Test
    void indexShowsUnpaidOrderCounts() throws Exception {
        var empty = new ActionRequiredAgingSummary(0L, 0L);
        when(orderQueries.getActionRequiredAgingSummary()).thenReturn(empty);
        when(orderQueries.getUnassignedActionRequiredAgingSummary()).thenReturn(empty);
        when(orderQueries.getMyAssignedActionRequiredAgingSummary(20L)).thenReturn(empty);
        AdminUserDetails adminUser = new AdminUserDetails(20L, "admin", "password", true,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        var auth = authentication(new UsernamePasswordAuthenticationToken(adminUser, adminUser.getPassword(), adminUser.getAuthorities()));
        when(unpaidOrders.summary()).thenReturn(
                new com.example.ecsite.service.unpaidclosure.AdminUnpaidOrderQueries.Summary(7, 2));
        String html = mockMvc.perform(get("/admin").with(auth)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        org.assertj.core.api.Assertions.assertThat(html).contains("<strong>7</strong>", "終了処理が止まっている 2件", "/admin/unpaid-orders");

        when(unpaidOrders.summary()).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("down"));
        mockMvc.perform(get("/admin").with(auth)).andExpect(status().isOk())
                .andExpect(model().attribute("unpaidOrderSummary", (Object) null));
    }

    /** Feature136-C3: emergency shipping counts link to the filtered list; a failure only hides them. */
    @Test
    void indexShowsEmergencyShippingCountsWithFilterLinks() throws Exception {
        var empty = new ActionRequiredAgingSummary(0L, 0L);
        when(orderQueries.getActionRequiredAgingSummary()).thenReturn(empty);
        when(orderQueries.getUnassignedActionRequiredAgingSummary()).thenReturn(empty);
        when(orderQueries.getMyAssignedActionRequiredAgingSummary(20L)).thenReturn(empty);
        AdminUserDetails adminUser = new AdminUserDetails(20L, "admin", "password", true,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        var auth = authentication(new UsernamePasswordAuthenticationToken(adminUser, adminUser.getPassword(), adminUser.getAuthorities()));
        when(emergencyShippings.summary()).thenReturn(
                new com.example.ecsite.service.emergency.AdminEmergencyShippingQueries.Summary(4));
        String html = mockMvc.perform(get("/admin").with(auth)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        org.assertj.core.api.Assertions.assertThat(html).contains("緊急出荷・未出荷",
                "/admin/emergency-shipments?from=&amp;to=&amp;shipment=UNSHIPPED&amp;file=ALL")
                .doesNotContain("CSV未ダウンロード", "csv=");
        org.assertj.core.api.Assertions.assertThat(html).containsPattern("<strong>4</strong>");

        when(emergencyShippings.summary()).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("down"));
        String failed = mockMvc.perform(get("/admin").with(auth)).andExpect(status().isOk())
                .andExpect(model().attribute("emergencyShippingSummary", (Object) null))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        org.assertj.core.api.Assertions.assertThat(failed).contains("緊急出荷・未出荷");
    }

    /** Feature137-C: warehouse file output counts (failed by kind, pending over 30 minutes); a failure only hides them. */
    @Test
    void indexShowsWarehouseFileOutputCounts() throws Exception {
        var empty = new ActionRequiredAgingSummary(0L, 0L);
        when(orderQueries.getActionRequiredAgingSummary()).thenReturn(empty);
        when(orderQueries.getUnassignedActionRequiredAgingSummary()).thenReturn(empty);
        when(orderQueries.getMyAssignedActionRequiredAgingSummary(20L)).thenReturn(empty);
        AdminUserDetails adminUser = new AdminUserDetails(20L, "admin", "password", true,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        var auth = authentication(new UsernamePasswordAuthenticationToken(adminUser, adminUser.getPassword(), adminUser.getAuthorities()));
        when(warehouseFileOutputs.summary(java.time.Duration.ofMinutes(30))).thenReturn(
                new com.example.ecsite.service.warehouse.WarehouseFileOutputStore.Summary(2, 1, 5));
        String html = mockMvc.perform(get("/admin").with(auth)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        org.assertj.core.api.Assertions.assertThat(html).contains("倉庫ファイル・出力失敗", "（14:05 出力 2件・緊急出荷 1件）",
                "倉庫ファイル・出力待ち（30分超）", "/admin/warehouse-exports",
                "/admin/emergency-shipments?from=&amp;to=&amp;shipment=ALL&amp;file=FAILED")
                .containsPattern("action-required-danger\">3<").containsPattern("action-required-danger\">5<");

        when(warehouseFileOutputs.summary(java.time.Duration.ofMinutes(30)))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("down"));
        mockMvc.perform(get("/admin").with(auth)).andExpect(status().isOk())
                .andExpect(model().attribute("warehouseFileSummary", (Object) null));
    }
}
