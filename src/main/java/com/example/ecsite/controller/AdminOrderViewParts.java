package com.example.ecsite.controller;

import com.example.ecsite.entity.Order;
import com.example.ecsite.service.changeclosure.AbortCancelConfirmationService;
import com.example.ecsite.service.changeclosure.ChangeFlowClosureStore;
import com.example.ecsite.service.changeclosure.ExpiredChangeClosureService;
import com.example.ecsite.service.emergency.EmergencyShippingCsvService;
import com.example.ecsite.service.emergency.EmergencyShippingStore;
import com.example.ecsite.service.notification.AdminCustomerNotificationQueries;
import com.example.ecsite.service.payment.AdminAuthorizationExpiryQueries;
import com.example.ecsite.service.payment.ExpiredAuthorizationCancellationService;
import com.example.ecsite.service.shippingstop.ShippingStopService;
import com.example.ecsite.service.threedsflow.ThreeDsFlowCancellationStore;
import com.example.ecsite.service.unpaidclosure.UnpaidOrderClosureStore;
import com.example.ecsite.service.warehouse.OrderShipmentTrackingReader;
import com.example.ecsite.service.warehouse.WarehouseFileOutputStore;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.ui.Model;

import java.util.List;
import java.util.Map;

/**
 * Feature157-D: the parts of the admin order pages that later Features added (shipment tracking,
 * emergency shipping, authorization expiry, customer mail, and the records of the closing and
 * stopping operations).
 *
 * <p>Spring always injects every part. Hand-built test fixtures set only the parts they look at;
 * a part that is not set shows nothing.
 */
@Component
public class AdminOrderViewParts {

    public record ChangeClosureRow(
            ChangeFlowClosureStore.Closure closure, List<ChangeFlowClosureStore.Send> sends) {}

    public record UnpaidClosureRow(
            UnpaidOrderClosureStore.Closure closure, List<UnpaidOrderClosureStore.Send> sends) {}

    private OrderShipmentTrackingReader shipmentTracking;
    private AdminCustomerNotificationQueries customerNotifications;
    private EmergencyShippingStore emergencyShipping;
    private EmergencyShippingCsvService emergencyShippingCsv;
    private WarehouseFileOutputStore warehouseFileOutputs;
    private AdminAuthorizationExpiryQueries authorizationExpiries;
    private ExpiredAuthorizationCancellationService expiredCancellations;
    private UnpaidOrderClosureStore unpaidClosures;
    private ThreeDsFlowCancellationStore threeDsFlowCancellations;
    private ChangeFlowClosureStore changeClosures;
    private ExpiredChangeClosureService expiredChangeClosures;
    private AbortCancelConfirmationService abortCancelConfirmations;
    private ShippingStopService shippingStops;

    /** Feature132-C. */
    @Autowired
    void setShipmentTracking(OrderShipmentTrackingReader shipmentTracking) {
        this.shipmentTracking = shipmentTracking;
    }

    /** Feature133-C. */
    @Autowired
    void setCustomerNotifications(AdminCustomerNotificationQueries customerNotifications) {
        this.customerNotifications = customerNotifications;
    }

    /** Feature136-A. */
    @Autowired
    void setEmergencyShipping(EmergencyShippingStore emergencyShipping) {
        this.emergencyShipping = emergencyShipping;
    }

    /** Feature136-C2. */
    @Autowired
    void setEmergencyShippingCsv(EmergencyShippingCsvService emergencyShippingCsv) {
        this.emergencyShippingCsv = emergencyShippingCsv;
    }

    /** Feature137-C: the warehouse file output of an emergency-shipped order. */
    @Autowired
    void setWarehouseFileOutputs(WarehouseFileOutputStore warehouseFileOutputs) {
        this.warehouseFileOutputs = warehouseFileOutputs;
    }

    /** Feature135-A2. */
    @Autowired
    void setAuthorizationExpiries(AdminAuthorizationExpiryQueries authorizationExpiries) {
        this.authorizationExpiries = authorizationExpiries;
    }

    /** Feature135-B1. */
    @Autowired
    void setExpiredCancellations(ExpiredAuthorizationCancellationService expiredCancellations) {
        this.expiredCancellations = expiredCancellations;
    }

    /** Feature142-A. */
    @Autowired
    void setUnpaidClosures(UnpaidOrderClosureStore unpaidClosures) {
        this.unpaidClosures = unpaidClosures;
    }

    /** Feature153-B. */
    @Autowired
    void setThreeDsFlowCancellations(ThreeDsFlowCancellationStore threeDsFlowCancellations) {
        this.threeDsFlowCancellations = threeDsFlowCancellations;
    }

    /** Feature143-A. */
    @Autowired
    void setChangeClosures(ChangeFlowClosureStore changeClosures) {
        this.changeClosures = changeClosures;
    }

    /** Feature144. */
    @Autowired
    void setExpiredChangeClosures(ExpiredChangeClosureService expiredChangeClosures) {
        this.expiredChangeClosures = expiredChangeClosures;
    }

    /** Feature156-C. */
    @Autowired
    void setAbortCancelConfirmations(AbortCancelConfirmationService abortCancelConfirmations) {
        this.abortCancelConfirmations = abortCancelConfirmations;
    }

    /** Feature146. */
    @Autowired
    void setShippingStops(ShippingStopService shippingStops) {
        this.shippingStops = shippingStops;
    }

    /** The authorization expiry badges of the order list. */
    Map<Long, AdminAuthorizationExpiryQueries.Badge> expiryBadges(List<Long> orderIds) {
        return authorizationExpiries == null ? Map.of() : authorizationExpiries.badges(orderIds);
    }

    /**
     * Adds the later Features' parts of the order detail page. {@code id} is the requested order
     * id; the order's own id is read only for the parts that are set.
     */
    void addDetail(long id, Order order, Model model) {
        model.addAttribute(
                "emergencyShipping",
                emergencyShipping == null ? null : emergencyShipping.find(order.getId()).orElse(null));
        model.addAttribute(
                "emergencyShippingCsvDownloads",
                emergencyShippingCsv == null
                        ? List.of()
                        : emergencyShippingCsv.downloads(order.getId()));
        var emergencyFileOutput =
                warehouseFileOutputs == null
                        ? null
                        : warehouseFileOutputs.forOrder(order.getId()).orElse(null);
        model.addAttribute("emergencyFileOutput", emergencyFileOutput);
        model.addAttribute(
                "emergencyFileOutputRetries",
                emergencyFileOutput == null
                        ? List.of()
                        : warehouseFileOutputs.retries(emergencyFileOutput.id()));
        model.addAttribute(
                "emergencyShippingAllowed",
                emergencyShipping != null
                        && emergencyShipping.isAllowed(AdminOrderRedirects.currentAdminId()));
        model.addAttribute(
                "shipmentTracking",
                shipmentTracking == null ? null : shipmentTracking.find(order.getId()).orElse(null));
        model.addAttribute(
                "authorizationExpiry",
                authorizationExpiries == null ? null : authorizationExpiries.forOrder(order.getId()));
        model.addAttribute(
                "canCancelExpiredAuthorization",
                expiredCancellations != null && expiredCancellations.available(order.getId()));
        model.addAttribute(
                "customerNotifications",
                customerNotifications == null
                        ? List.of()
                        : customerNotifications.byOrder(order.getId()));
        addUnpaidClosure(id, model);
        addThreeDsFlowCancellations(id, model);
        addChangeClosure(id, model);
        addExpiredChangeClosure(id, model);
        addAbortCancelConfirmation(id, model);
        addShippingStop(id, model);
    }

    private void addUnpaidClosure(long orderId, Model model) {
        if (unpaidClosures == null) return;
        var closures =
                unpaidClosures.forOrder(orderId).stream()
                        .map(c -> new UnpaidClosureRow(c, unpaidClosures.sends(c.id())))
                        .toList();
        boolean open = closures.stream().anyMatch(r -> r.closure().open());
        model.addAttribute("unpaidClosures", closures);
        model.addAttribute("unpaidClosureOpen", open);
        model.addAttribute("canCloseUnpaid", open || unpaidClosures.closable(orderId));
        model.addAttribute("unpaidWithoutFlow", unpaidClosures.withoutFlow(orderId));
    }

    private void addThreeDsFlowCancellations(long orderId, Model model) {
        if (threeDsFlowCancellations == null) return;
        model.addAttribute(
                "threeDsFlowCancellations", threeDsFlowCancellations.forOrderView(orderId));
    }

    private void addChangeClosure(long orderId, Model model) {
        if (changeClosures == null) return;
        var closures =
                changeClosures.forOrder(orderId).stream()
                        .map(c -> new ChangeClosureRow(c, changeClosures.sends(c.id())))
                        .toList();
        boolean open = closures.stream().anyMatch(r -> r.closure().open());
        model.addAttribute("changeClosures", closures);
        model.addAttribute("changeClosureOpen", open);
        model.addAttribute(
                "canCloseChange", open || changeClosures.closableOperation(orderId).isPresent());
    }

    private void addExpiredChangeClosure(long orderId, Model model) {
        if (expiredChangeClosures == null) return;
        model.addAttribute("expiredChangeClosures", expiredChangeClosures.forOrder(orderId));
        model.addAttribute(
                "canCloseExpiredChange",
                expiredChangeClosures.closableOperation(orderId).isPresent());
    }

    private void addAbortCancelConfirmation(long orderId, Model model) {
        if (abortCancelConfirmations == null) return;
        model.addAttribute("abortCancelConfirmations", abortCancelConfirmations.forOrder(orderId));
        model.addAttribute(
                "canConfirmAbortCancel",
                abortCancelConfirmations.confirmableOperation(orderId).isPresent());
    }

    private void addShippingStop(long orderId, Model model) {
        if (shippingStops == null) return;
        Long admin = AdminOrderRedirects.currentAdminId();
        model.addAttribute("shippingStop", shippingStops.view(orderId, admin == null ? 0L : admin));
    }
}
