package com.example.ecsite.service.payment;

import com.example.ecsite.entity.Order;
import com.example.ecsite.entity.PaymentTransactionPurpose;
import com.example.ecsite.exception.OrderNotFoundException;
import com.example.ecsite.payment.*;
import com.example.ecsite.repository.OrderRepository;
import com.example.ecsite.service.OrderAcceptanceService;
import com.example.ecsite.service.OrderService;
import com.example.ecsite.service.unpaidclosure.UnpaidOrderClosureStore;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PaymentAuthorizationResultService {
    private final OrderRepository orderRepository;
    private final PaymentService paymentService;
    private final OrderService orderService;
    private final OrderAcceptanceService acceptance;
    private UnpaidOrderClosureStore closures;

    /** Feature142-A: Spring always injects it; hand-built unit fixtures predate V110, which still guards the database. */
    @Autowired
    void setUnpaidOrderClosures(UnpaidOrderClosureStore closures) {
        this.closures = closures;
    }

    public PaymentAuthorizationResultService(OrderRepository orderRepository, PaymentService paymentService, OrderService orderService,
            OrderAcceptanceService acceptance) {
        this.orderRepository = orderRepository;
        this.paymentService = paymentService;
        this.orderService = orderService;
        this.acceptance = acceptance;
    }

    @Transactional
    public PaymentResultApplication apply(PaymentOperationSnapshot snapshot, AuthorizationResult result) {
        Order order = orderRepository.findByIdForUpdate(snapshot.orderId())
                .orElseThrow(() -> new OrderNotFoundException(snapshot.orderId()));
        boolean closing = closures != null && closures.isOpen(snapshot.orderId());
        // Its cancel may still reach the Payment Flow; decided under the Order lock a closure is requested with.
        if (closing && result.status() == AuthorizationResultStatus.AUTHORIZED) return PaymentResultApplication.DEFERRED;
        PaymentResultApplication outcome = paymentService.applyAuthorizationResult(order, snapshot, result);
        if (outcome == PaymentResultApplication.APPLIED && result.status() == AuthorizationResultStatus.FAILED) {
            if (closing) {
                orderService.cancelUnpaidOrder(snapshot.orderId());
                closures.markClosed(snapshot.orderId());
            } else {
                orderService.cancelOrderForPaymentFailure(snapshot.orderId());
            }
        }
        // Feature127: the first successful initial authorization formally accepts the order in
        // this same transaction. Customer return, webhook and reconciliation all converge here.
        if (outcome == PaymentResultApplication.APPLIED && result.status() == AuthorizationResultStatus.AUTHORIZED
                && snapshot.purpose() == PaymentTransactionPurpose.INITIAL_ORDER_AUTHORIZATION)
            acceptance.acceptAfterInitialAuthorization(order, snapshot.paymentId(), snapshot.transactionId());
        return outcome;
    }

    /**
     * Feature179: closes an unpaid order whose Payment Flow id was never recorded, without PAY.JP: the authorization and
     * payment fail, the order is cancelled (stock returned, the customer told) and the open closure is marked CLOSED,
     * all in one transaction under the order lock. False when anything changed; the caller then releases the closure.
     */
    @Transactional
    public boolean closeWithoutProviderId(PaymentOperationSnapshot snapshot) {
        Order order = orderRepository.findByIdForUpdate(snapshot.orderId())
                .orElseThrow(() -> new OrderNotFoundException(snapshot.orderId()));
        if (closures == null || closures.open(snapshot.orderId())
                .filter(c -> c.flowId() == null && c.paymentId() == snapshot.paymentId()
                        && c.transactionId() == snapshot.transactionId()).isEmpty()) return false;
        if (paymentService.failWithoutProviderId(order, snapshot) != PaymentResultApplication.APPLIED) return false;
        orderService.cancelUnpaidOrder(snapshot.orderId());
        closures.markClosed(snapshot.orderId());
        return true;
    }

    @Transactional
    public PaymentResultApplication setProviderPaymentId(PaymentOperationSnapshot snapshot, String providerPaymentId) {
        Order order = orderRepository.findByIdForUpdate(snapshot.orderId())
                .orElseThrow(() -> new OrderNotFoundException(snapshot.orderId()));
        return paymentService.setProviderPaymentId(order, snapshot, providerPaymentId);
    }
}
