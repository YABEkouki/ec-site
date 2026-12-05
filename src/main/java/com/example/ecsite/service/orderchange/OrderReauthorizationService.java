package com.example.ecsite.service.orderchange;

import com.example.ecsite.entity.*;
import com.example.ecsite.payment.*;
import com.example.ecsite.payment.orderchange.*;
import com.example.ecsite.service.order.evidence.OrderEditApplicationPlan;
import com.example.ecsite.service.payment.*;

import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.*;

import java.util.*;

/**
 * Internal business orchestration only. No customer endpoint, scheduler, automatic confirm or
 * new-key recovery. Every provider call is outside the short independent transactions in the result
 * component.
 */
@Service
@Transactional(propagation = Propagation.NEVER)
public class OrderReauthorizationService {
    private final OrderReauthorizationTransactions results;
    private final PaymentGateway gateway;
    private final OrderChangeRequestSender sender;

    public OrderReauthorizationService(
            OrderReauthorizationTransactions results,
            PaymentGateway gateway,
            OrderChangeFinancialRequestStore requests,
            PlatformTransactionManager manager) {
        this.results = results;
        this.gateway = gateway;
        this.sender = new OrderChangeRequestSender(requests, gateway, manager);
    }

    /**
     * Feature154-D2: the only entry; the legacy quantity-increase route (advance without an order
     * edit owner) is gone.
     */
    public OrderReauthorizationTransactions.View advanceForOrderEdit(
            long orderId,
            UUID operationId,
            OrderEditApplicationPlan.Ownership owner) {
        Objects.requireNonNull(owner);
        var view = results.prepareForOrderEdit(orderId, operationId, owner);
        if (stopped(view) || view.abortRequested()) return view;
        if (view.newFlow() == null) {
            try {
                var created = sender.send(Objects.requireNonNull(view.createRequest()), owner);
                view =
                        results.attachFlow(
                                orderId, operationId, created == null ? null : created.id());
            } catch (OrderChangeFinancialRequestStore.DispatchDeadlinePassed late) {
                return results.createDeadlinePassed(orderId, operationId);
            } catch (OrderChangeFinancialRequestStore.DispatchUnavailable consumed) {
                return results.createDispatchUnavailable(orderId, operationId);
            } catch (PaymentGatewayException failure) {
                return results.failed(orderId, operationId, true, failure.category());
            } catch (IllegalStateException
                    | InvalidDataAccessApiUsageException failure) {
                return results.dispatchBlocked(orderId, operationId, true);
            }
            if (stopped(view) || view.abortRequested()) return view;
        }
        // GET, not the CREATE response or a webhook event name, establishes authorization.
        if (List.of("AUTHORIZING", "AUTH_UNKNOWN", "REQUIRES_ACTION", "AUTHORIZED")
                .contains(view.state())) {
            try {
                var observed = gateway.observeOrderChangeFlow(view.newFlow());
                view = results.authorization(orderId, operationId, observed);
                if (!view.abortRequested() && "AUTHORIZED".equals(view.state())) {
                    var old = gateway.observeOrderChangeFlow(view.oldFlow());
                    view = results.decideForOrderEdit(orderId, operationId, observed, old, owner);
                }
            } catch (PaymentGatewayException failure) {
                return results.describe(orderId, operationId);
            }
        }
        if (view.abortRequested() || "REQUIRES_ACTION".equals(view.state()) || stopped(view))
            return view;
        if (List.of("OLD_CANCEL_PENDING", "OLD_CANCEL_UNKNOWN", "ABORTING", "ABORT_UNKNOWN")
                .contains(view.state())) {
            boolean abort = view.state().startsWith("ABORT");
            // UNKNOWN is GET-only, including requests predating dispatch tracking.
            try {
                if (!view.state().endsWith("UNKNOWN"))
                    sender.send(
                            Objects.requireNonNull(
                                    abort ? view.abortRequest() : view.oldCancelRequest()),
                            owner);
            } catch (OrderChangeFinancialRequestStore.DispatchUnavailable consumed) {
                // Another worker or an earlier process consumed the only send permit. Observe
                // below.
            } catch (PaymentGatewayException unknown) {
                // Even a lost Cancel response may have succeeded. No automatic POST retry.
                results.cancelFailed(orderId, operationId, abort, unknown.category());
            } catch (IllegalStateException
                    | InvalidDataAccessApiUsageException blocked) {
                // A closed POST window still permits a safe GET to discover completed cancellation.
                view = results.dispatchBlocked(orderId, operationId, false);
            }
            try {
                view =
                        results.cancellation(
                                orderId,
                                operationId,
                                abort,
                                gateway.observeOrderChangeFlow(
                                        abort ? view.newFlow() : view.oldFlow()));
            } catch (PaymentGatewayException unknown) {
                return results.describe(orderId, operationId);
            }
        }
        // COMMIT_PENDING is applied by the order edit itself (OrderEditApplicationTransactions),
        // not here.
        return view;
    }

    /**
     * GET-only result convergence used by webhook, reconciliation and explicit restart recovery.
     */
    public PaymentSynchronizationOutcome synchronize(PaymentOperationSnapshot snapshot) {
        if (!PaymentTransaction.isOrderChangePurpose(snapshot.type(), snapshot.purpose()))
            return PaymentSynchronizationOutcome.SKIPPED;
        final OrderReauthorizationTransactions.View initial;
        try {
            initial = results.forSnapshot(snapshot);
        } catch (IllegalArgumentException conflict) {
            return PaymentSynchronizationOutcome.CONFLICT;
        }
        if (stopped(initial) || initial.flowClosed()) return PaymentSynchronizationOutcome.SKIPPED;
        if (snapshot.providerPaymentId() == null) return PaymentSynchronizationOutcome.WAITING;
        var observed = gateway.observeOrderChangeFlow(snapshot.providerPaymentId());
        final OrderReauthorizationTransactions.View applied;
        try {
            applied =
                    snapshot.purpose() == PaymentTransactionPurpose.ORDER_CHANGE_AUTHORIZATION
                            ? results.authorization(initial.orderId(), initial.id(), observed)
                            : results.cancellation(
                                    initial.orderId(),
                                    initial.id(),
                                    snapshot.purpose()
                                            == PaymentTransactionPurpose
                                                    .ORDER_CHANGE_NEW_AUTH_ABORT,
                                    observed);
        } catch (IllegalArgumentException identityConflict) {
            return PaymentSynchronizationOutcome.CONFLICT;
        }
        var view = applied;
        if (view.flowClosed()) return PaymentSynchronizationOutcome.SKIPPED;
        return List.of(
                                "AUTHORIZING",
                                "AUTH_UNKNOWN",
                                "REQUIRES_ACTION",
                                "OLD_CANCEL_UNKNOWN",
                                "ABORT_UNKNOWN")
                        .contains(view.state())
                ? PaymentSynchronizationOutcome.WAITING
                : PaymentSynchronizationOutcome.APPLIED;
    }

    /**
     * Administrator/internal GET-only recovery. Unknown CREATE IDs remain stopped; no key is
     * replaced.
     */
    public OrderReauthorizationTransactions.View reconcile(long orderId, UUID operationId) {
        var view = results.describe(orderId, operationId);
        if (stopped(view) || view.flowClosed() || view.newFlow() == null) return view;
        if (view.oldCancelRequest() != null
                && results.hasUnstartedOrderEditOldCancellation(orderId, operationId)) return view;
        if (view.abortRequest() != null)
            view =
                    results.cancellation(
                            orderId,
                            operationId,
                            true,
                            gateway.observeOrderChangeFlow(view.newFlow()));
        else if (view.oldCancelRequest() != null)
            view =
                    results.cancellation(
                            orderId,
                            operationId,
                            false,
                            gateway.observeOrderChangeFlow(view.oldFlow()));
        else
            view =
                    results.authorization(
                            orderId, operationId, gateway.observeOrderChangeFlow(view.newFlow()));
        return view;
    }

    private boolean stopped(OrderReauthorizationTransactions.View view) {
        return List.of("COMPLETED", "ABORTED", "MANUAL_REVIEW").contains(view.state());
    }
}
