package com.example.ecsite.service;

import com.example.ecsite.entity.OrderStatus;
import com.example.ecsite.entity.OrderStatusHistoryActorType;
import com.example.ecsite.exception.InvalidOrderStatusException;
import com.example.ecsite.exception.OrderNotFoundException;
import com.example.ecsite.repository.OrderRepository;
import com.example.ecsite.service.payment.OrderPaymentGuard;
import com.example.ecsite.service.warehouse.WarehouseExportShipmentGuard;
import com.example.ecsite.service.warehouse.WarehouseShipmentActor;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ships a PAID order as the warehouse shipment import (system actor). Feature157-A removed the administrator's
 * manual "支払済み" and "発送済み" operations, so nothing in the application creates a PAID order any more; this
 * path stays for the warehouse import, which still reads PAID like the export and the emergency shipping.
 */
@Service
public class ManualOrderShipmentService {
    private final OrderRepository orders;
    private final OrderWriteContext context;
    private final OrderShipmentGuard shipmentGuard;
    private final OrderPaymentGuard paymentGuard;
    private final OrderStatusHistoryService histories;
    private WarehouseExportShipmentGuard exportGuard;

    /** Spring always injects it; hand-built unit fixtures predate Feature131 and V87 still guards the database. */
    @Autowired
    void setExportGuard(WarehouseExportShipmentGuard exportGuard) {
        this.exportGuard = exportGuard;
    }

    public ManualOrderShipmentService(OrderRepository orders, OrderWriteContext context, OrderShipmentGuard shipmentGuard,
            OrderPaymentGuard paymentGuard, OrderStatusHistoryService histories) {
        this.orders = orders; this.context = context; this.shipmentGuard = shipmentGuard;
        this.paymentGuard = paymentGuard; this.histories = histories;
    }

    /**
     * Feature132-A: ships an exported paid order as the system (warehouse shipment import), with no logged-in
     * administrator. Only the warehouse package can hold a {@link WarehouseShipmentActor}. Feature138-A: an
     * emergency-shipped order may ship this way as well.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void shipAsWarehouseImport(Long id, WarehouseShipmentActor actor) {
        if (id == null || id <= 0) throw new IllegalArgumentException("正の注文IDが必要です。");
        if (actor == null) throw new AccessDeniedException("倉庫出荷取込みの権限が必要です。");
        String actorName = actor.username();
        context.requireCleanWritableReadCommitted();
        var order = orders.findByIdForUpdate(id).orElseThrow(() -> new OrderNotFoundException(id));
        context.refreshWritableOrder(order);
        if (order.getStatus() != OrderStatus.PAID)
            throw new InvalidOrderStatusException("支払済みの注文だけを発送済みに変更できます。");
        shipmentGuard.requirePrepared(order);
        // Feature138-A: the system ships an exported order or an emergency-shipped order (V89/V103).
        if (exportGuard == null || !exportGuard.allowsSystemShipment(order))
            throw new InvalidOrderStatusException("倉庫出力または緊急出荷で出荷準備に移った注文だけを倉庫出荷取込みで発送できます。");
        paymentGuard.requireNoOrderChange(order);
        context.refreshPayments(order);
        paymentGuard.validateManualShipment(order);
        // Feature131/138: an exported or emergency-shipped paid order ships only as handed to the warehouse
        // (no payment, same revision and amount).
        if (exportGuard != null && !exportGuard.matchesExport(order, null))
            throw new InvalidOrderStatusException("倉庫へ出力した内容と注文が一致しないため、発送できません。");
        var now = orders.findCurrentTimeInTokyo();
        order.confirmManualShipment(now, null, actorName);
        histories.record(order, OrderStatus.PAID, OrderStatus.SHIPPED, OrderStatusHistoryActorType.SYSTEM, null, actorName, null);
    }
}
