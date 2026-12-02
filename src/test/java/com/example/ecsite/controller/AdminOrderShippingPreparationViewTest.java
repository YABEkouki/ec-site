package com.example.ecsite.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.*;
import java.nio.charset.StandardCharsets;
import com.example.ecsite.entity.Order;
import com.example.ecsite.entity.OrderStatus;
import com.example.ecsite.service.*;
import com.example.ecsite.service.payment.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.web.csrf.*;
import org.springframework.security.web.servlet.support.csrf.CsrfRequestDataValueProcessor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.view.ThymeleafViewResolver;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

class AdminOrderShippingPreparationViewTest {
    private static final LocalDateTime DEADLINE = LocalDateTime.of(2026, 10, 16, 14, 0);
    private final OrderService orders = mock(OrderService.class);
    private final PaymentService payments = mock(PaymentService.class);
    private final OrderPaymentViewReadService paymentViewReader = mock(OrderPaymentViewReadService.class);
    private final PaymentCaptureService captures = mock(PaymentCaptureService.class);
    private final AdminPaymentCancellationService cancellations = mock(AdminPaymentCancellationService.class);
    private final com.example.ecsite.service.orderchange.AdminOrderHoldViewService holds =
            mock(com.example.ecsite.service.orderchange.AdminOrderHoldViewService.class);
    private final Order order = com.example.ecsite.support.TestOrders.accepted(1L, 100, DEADLINE.withHour(10), DEADLINE);
    private final com.example.ecsite.service.emergency.EmergencyShippingStore emergency =
            mock(com.example.ecsite.service.emergency.EmergencyShippingStore.class);
    private boolean allowed = true;
    private java.util.Optional<com.example.ecsite.service.emergency.EmergencyShippingStore.Record> record = java.util.Optional.empty();
    private final com.example.ecsite.service.emergency.EmergencyShippingCsvService emergencyCsv =
            mock(com.example.ecsite.service.emergency.EmergencyShippingCsvService.class);
    private java.util.List<com.example.ecsite.service.emergency.EmergencyShippingCsvService.DownloadRecord> csvDownloads = java.util.List.of();
    private final com.example.ecsite.service.warehouse.WarehouseFileOutputStore fileOutputs =
            mock(com.example.ecsite.service.warehouse.WarehouseFileOutputStore.class);
    private java.util.Optional<com.example.ecsite.service.warehouse.WarehouseFileOutputStore.Output> fileOutput = java.util.Optional.empty();
    private final String returnUrl = "/admin/orders?page=2&size=20&sort=id,desc";

    private MockMvc mvc(LocalDateTime now) {
        ReflectionTestUtils.setField(order, "id", 42L);
        when(orders.findOrderWithItems(42L)).thenReturn(order);
        var factory = new OrderShippingPreparationViewFactory(new OrderModificationPolicy(),
                Clock.fixed(now.atZone(ZoneId.of("Asia/Tokyo")).toInstant(), ZoneId.of("Asia/Tokyo")));
        when(paymentViewReader.read(order)).thenReturn(OrderPaymentViewFactory.unavailable());
        var controller = new AdminOrderController(orders, mock(OrderCsvService.class),
                mock(OrderStatusHistoryService.class), mock(OrderNoteService.class),
                mock(OrderHandlingStatusHistoryService.class), mock(OrderShippingAddressHistoryService.class),
                mock(OrderAssigneeHistoryService.class), mock(OrderContentChangeHistoryService.class),
                mock(AdminAccountService.class), payments, captures, cancellations, factory, paymentViewReader, mock(com.example.ecsite.service.orderchange.AdminOldCancelRecoveryViewService.class), holds);
        when(emergency.isAllowed(org.mockito.ArgumentMatchers.any())).thenReturn(allowed);
        when(emergency.find(42L)).thenReturn(record);
        controller.setEmergencyShipping(emergency);
        when(emergencyCsv.downloads(42L)).thenReturn(csvDownloads);
        controller.setEmergencyShippingCsv(emergencyCsv);
        when(fileOutputs.forOrder(42L)).thenReturn(fileOutput);
        when(fileOutputs.retries(9L)).thenReturn(java.util.List.of());
        controller.setWarehouseFileOutputs(fileOutputs);
        var resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/"); resolver.setSuffix(".html");
        resolver.setTemplateMode("HTML"); resolver.setCharacterEncoding("UTF-8");
        var engine = new SpringTemplateEngine(); engine.setTemplateResolver(resolver);
        var views = new ThymeleafViewResolver(); views.setTemplateEngine(engine);
        views.setCharacterEncoding("UTF-8"); views.setContentType("text/html;charset=UTF-8");
        var mvc = MockMvcBuilders.standaloneSetup(controller).setViewResolvers(views)
                .addFilters(new CsrfFilter(new HttpSessionCsrfTokenRepository())).build();
        ReflectionTestUtils.invokeMethod(mvc.getDispatcherServlet().getWebApplicationContext(),
                "addBean", "requestDataValueProcessor", new CsrfRequestDataValueProcessor());
        return mvc;
    }

    private String render(LocalDateTime now) throws Exception {
        OrderStatus originalStatus = order.getStatus();
        LocalDateTime originalStartedAt = order.getShippingPreparationStartedAt();
        Long originalActor = order.getShippingPreparationStartedByAccountId();
        String originalUsername = order.getShippingPreparationStartedByUsername();
        var result = mvc(now).perform(get("/admin/orders/42").param("returnUrl", returnUrl)).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        var model = result.getModelAndView().getModel();
        assertThat(model).containsKeys("order", "shippingPreparationView", "canCaptureForShipment",
                "statusHistories", "orderNotes", "orderNoteForm", "handlingStatuses", "handlingStatusHistories",
                "shippingAddressHistories", "assigneeHistories", "handlingStatusForm", "assignableAdmins");
        assertThat(model.get("returnUrl")).isEqualTo(returnUrl);
        assertThat(model.get("order")).isSameAs(order);
        verify(orders).findOrderWithItems(42L);
        verifyNoMoreInteractions(orders);
        verifyNoInteractions(captures, cancellations);
        verify(paymentViewReader).read(order);
        verifyNoInteractions(payments);
        assertThat(order.getStatus()).isEqualTo(originalStatus);
        assertThat(order.getShippingPreparationStartedAt()).isEqualTo(originalStartedAt);
        assertThat(order.getShippingPreparationStartedByAccountId()).isEqualTo(originalActor);
        assertThat(order.getShippingPreparationStartedByUsername()).isEqualTo(originalUsername);
        assertThat(order.getContentRevision()).isZero();
        String html = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        if (((OrderShippingPreparationViewFactory.View) model.get("shippingPreparationView")).canStart() && allowed) {
            CsrfToken token = (CsrfToken) result.getRequest().getAttribute(CsrfToken.class.getName());
            assertThat(token).isNotNull();
            assertThat(token.getToken()).isNotBlank();
            String section = html.substring(html.indexOf("<section id=\"shipping-preparation\""), html.indexOf("<h2>注文操作</h2>"));
            assertThat(section).contains("value=\"" + token.getToken() + "\"");
        }
        return html;
    }

    @Test
    void candidateFormUsesRealTemplateAndCsrfEvenWithoutCaptureEligibility() throws Exception {
        // canCaptureForShipment defaults false: it must not gate the preparation button.
        String html = render(DEADLINE);
        String section = html.substring(html.indexOf("<section id=\"shipping-preparation\""), html.indexOf("<h2>注文操作</h2>"));
        assertThat(section).contains("発送準備", "緊急出荷として発送準備を開始する", "受付時に", "最終判定",
                "action=\"/admin/orders/42/start-shipping-preparation\"", "method=\"post\"",
                "name=\"returnUrl\"", "page=2&amp;size=20&amp;sort=id,desc", "name=\"_csrf\"",
                // Feature136: required reason and the revision the administrator is looking at.
                "<textarea", "name=\"reason\"", "maxlength=\"500\"", "required",
                "name=\"expectedContentRevision\" value=\"0\"", "自動出力の対象外");
        assertThat(section).doesNotContain("name=\"actorId\"", "name=\"username\"", "name=\"paymentId\"",
                "emergency-shipping-not-allowed");
        assertThat(order.getShippingPreparationStartedAt()).isNull();
    }

    @Test
    void administratorWithoutPermissionSeesNoForm() throws Exception {
        allowed = false;
        String html = render(DEADLINE);
        String section = html.substring(html.indexOf("<section id=\"shipping-preparation\""), html.indexOf("<h2>注文操作</h2>"));
        assertThat(section).contains("emergency-shipping-not-allowed", "緊急出荷権限のある管理者だけ")
                .doesNotContain("<form", "発送準備を開始する");
    }

    @Test
    void emergencyRecordShowsEscapedReasonAndOperationTime() throws Exception {
        order.beginShippingPreparation(DEADLINE, 7L, "admin");
        record = java.util.Optional.of(new com.example.ecsite.service.emergency.EmergencyShippingStore.Record(
                1L, 42L, 7L, "admin", "<b>顧客の要望</b>\n至急", DEADLINE, "ORDERED", 3, 1200, 5L, DEADLINE,
                DEADLINE.plusSeconds(1), com.example.ecsite.service.emergency.EmergencyShippingMode.AFTER_DEADLINE, null, null));
        assertThat(render(DEADLINE)).contains("緊急出荷（管理者）", "変更期限後", "&lt;b&gt;顧客の要望&lt;/b&gt;", "2026/10/16 14:00:01",
                "版 3 / 合計 1200円 / ORDERED").doesNotContain("<b>顧客の要望</b>", "旧手動準備");
    }

    @Test
    void preparationWithoutRecordIsShownAsLegacy() throws Exception {
        order.beginShippingPreparation(DEADLINE, 7L, "admin");
        assertThat(render(DEADLINE)).contains("旧手動準備（理由なし）").doesNotContain("緊急出荷の理由", "emergency-shipping-file");
    }

    // Feature136-C2: the per-order warehouse CSV of an emergency-shipped order and its download history.
    private void emergencyRecord() {
        order.beginShippingPreparation(DEADLINE, 7L, "admin");
        record = java.util.Optional.of(new com.example.ecsite.service.emergency.EmergencyShippingStore.Record(
                1L, 42L, 7L, "admin", "至急", DEADLINE, "ORDERED", 3, 1200, 5L, DEADLINE,
                DEADLINE.plusSeconds(1), com.example.ecsite.service.emergency.EmergencyShippingMode.AFTER_DEADLINE, null, null));
    }

    /** Feature137-C: the file output replaces the CSV download; a failed output offers the re-output. */
    @Test
    void emergencyRecordShowsItsWarehouseFileOutputWithoutAnyDownload() throws Exception {
        emergencyRecord();
        fileOutput = java.util.Optional.of(new com.example.ecsite.service.warehouse.WarehouseFileOutputStore.Output(9L,
                com.example.ecsite.service.warehouse.WarehouseFileOutputStore.Kind.EMERGENCY, null, 42L, "E1", DEADLINE.toLocalDate(),
                "warehouse-header-20261016-E1.csv", "warehouse-detail-20261016-E1.csv", 1, 2,
                com.example.ecsite.service.warehouse.WarehouseFileOutputStore.State.FAILED, 12, DEADLINE, DEADLINE,
                "<i>出力フォルダーがありません</i>", null, null, null, DEADLINE));
        assertThat(render(DEADLINE)).contains("emergency-shipping-file", "warehouse-header-20261016-E1.csv",
                "warehouse-detail-20261016-E1.csv", "出力失敗", "&lt;i&gt;出力フォルダーがありません&lt;/i&gt;",
                "action=\"/admin/warehouse-file-outputs/9/retry\"", "_csrf")
                .doesNotContain("<i>出力フォルダーがありません</i>", "emergency-shipping/csv", "location.reload()",
                        "emergency-shipping-csv-downloads", "emergency-shipping-file-none", "ダウンロードする");
    }

    @Test
    void anEmergencyRecordedBeforeTheFileOutputSaysSo() throws Exception {
        emergencyRecord();
        assertThat(render(DEADLINE)).contains("emergency-shipping-file-none").doesNotContain("/retry");
    }

    @Test
    void pastEmergencyCsvDownloadsRemainListedEscapedAsHistory() throws Exception {
        emergencyRecord();
        csvDownloads = java.util.List.of(new com.example.ecsite.service.emergency.EmergencyShippingCsvService.DownloadRecord(
                5L, "<i>admin</i>", DEADLINE.plusMinutes(3).plusSeconds(4), 2, "emergency-shipping-42-20261016-140304.csv"));
        assertThat(render(DEADLINE)).contains("emergency-shipping-csv-downloads", "CSVダウンロード履歴（ファイル出力の導入前）",
                "2026/10/16 14:03:04", "&lt;i&gt;admin&lt;/i&gt;", "emergency-shipping-42-20261016-140304.csv")
                .doesNotContain("<i>admin</i>");
    }

    /** Feature137 decision 8: a prepared ORDERED order is shown as 出荷準備中. */
    @Test
    void aPreparedOrderIsShownAsInShippingPreparation() throws Exception {
        emergencyRecord();
        assertThat(render(DEADLINE)).contains(">出荷準備中<");
    }

    @Test
    void anUnpreparedOrderIsShownWithItsStatus() throws Exception {
        assertThat(render(DEADLINE)).doesNotContain(">出荷準備中<");
    }

    @Test
    void startedSnapshotIsEscapedAndButtonHidden() throws Exception {
        order.beginShippingPreparation(DEADLINE, 7L, "<script>alert(1)</script>");
        String html = render(DEADLINE);
        assertThat(html).contains("発送準備開始済み", "2026/10/16 14:00", "&lt;script&gt;alert(1)&lt;/script&gt;")
                .doesNotContain("<script>alert(1)</script>", "発送準備を開始する");
        assertThat(html).contains("開始管理者ID", ">7</");
    }

    @Test
    void beforeDeadlineHidesButton() throws Exception {
        assertThat(render(DEADLINE.minusNanos(1))).contains("変更期限前").doesNotContain("発送準備を開始する");
    }

    @Test
    void inconsistentMetadataWarnsAndHidesButton() throws Exception {
        ReflectionTestUtils.setField(order, "shippingPreparationStartedByAccountId", 7L);
        assertThat(render(DEADLINE)).contains("発送準備情報に不整合").doesNotContain("発送準備を開始する");
    }

    @ParameterizedTest
    @ValueSource(strings = {"SHIPPED", "CANCELLED"})
    void terminalOrderHidesButton(String status) throws Exception {
        ReflectionTestUtils.setField(order, "status", OrderStatus.valueOf(status));
        assertThat(render(DEADLINE)).doesNotContain("発送準備を開始する");
    }

    // Feature130-A: the order detail shows why shipping is held, using the shared hold table fragment.
    @Test
    void heldOrderShowsHoldSectionWithEscapedValuesAndManualNote() throws Exception {
        var item = new com.example.ecsite.service.orderchange.AdminOrderHoldViewService.Item(42L, "ORDERED",
                com.example.ecsite.service.orderchange.AdminOrderHoldViewService.Kind.ADMISSION,
                java.util.UUID.fromString("00000000-0000-0000-0000-000000000130"),
                com.example.ecsite.service.orderchange.AdminOrderHoldViewService.Category.EDIT_REVIEW_REQUIRED,
                "REVIEW_REQUIRED", "<b>REAUTHORIZATION_ABORTED</b>", null, null, null, "ACCEPTED", "ABORTED",
                "2026/10/16 14:05:00", 45, true);
        when(holds.listForOrder(42L)).thenReturn(java.util.List.of(item));
        String html = render(DEADLINE);
        String section = html.substring(html.indexOf("<h2>注文変更による出荷保留</h2>"), html.indexOf("<h2>注文情報</h2>"));
        assertThat(section).contains("一括編集受付：確認が必要", "管理者確認が必要", "滞留", "一括編集受付",
                "00000000-0000-0000-0000-000000000130", "（受付: ACCEPTED）", "（注文変更: ABORTED）",
                "&lt;b&gt;REAUTHORIZATION_ABORTED&lt;/b&gt;", "2026/10/16 14:05:00", "45分",
                // Feature130-B: an ABORTED change is closed automatically by reconciliation, not from the screen.
                "照合処理が受付を自動で終了します", "href=\"/admin/order-holds\"")
                .doesNotContain("<b>REAUTHORIZATION_ABORTED</b>", "<form", "<th>注文</th>");
    }

    @Test
    void orderWithoutHoldsHasNoHoldSection() throws Exception {
        assertThat(render(DEADLINE)).doesNotContain("注文変更による出荷保留");
        verify(holds).listForOrder(42L);
    }

    @Test
    void unavailableHoldViewStillRendersOrderDetail() throws Exception {
        when(holds.listForOrder(42L)).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("down"));
        assertThat(render(DEADLINE)).contains("注文変更による保留状況を取得できませんでした", "注文情報");
    }
}
