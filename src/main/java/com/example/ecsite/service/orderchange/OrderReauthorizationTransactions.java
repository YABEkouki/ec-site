package com.example.ecsite.service.orderchange;

import com.example.ecsite.config.*;
import com.example.ecsite.entity.*;
import com.example.ecsite.entity.Order;
import com.example.ecsite.payment.*;
import com.example.ecsite.payment.orderchange.*;
import com.example.ecsite.payment.payjp.PayJpPaymentFlowObservation;
import com.example.ecsite.repository.*;
import com.example.ecsite.service.*;
import com.example.ecsite.service.order.*;
import com.example.ecsite.service.order.evidence.OrderEditApplicationPlan;
import com.example.ecsite.service.order.evidence.OrderEditReauthorizationBridge;
import com.example.ecsite.service.payment.PaymentAuthorizationExpiryStore;
import com.example.ecsite.service.payment.PaymentOperationSnapshot;
import com.example.ecsite.service.pricing.*;

import jakarta.persistence.EntityManager;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.function.Function;

/**
 * Short Order -> operation -> all Payments -> transactions -> reservations -> Products
 * transactions. Provider observations enter here from HTTP, webhook or reconciliation; no network
 * calls occur here.
 */
@Service
@Transactional(propagation = Propagation.REQUIRES_NEW)
public class OrderReauthorizationTransactions {
    public record View(
            UUID id,
            long orderId,
            String state,
            Long newPaymentId,
            String newFlow,
            String oldFlow,
            Long createRequest,
            Long oldCancelRequest,
            Long abortRequest,
            boolean abortRequested,
            boolean flowClosed) {}

    private record Locked(
            Order order,
            Map<String, Object> operation,
            List<Payment> payments,
            List<PaymentTransaction> transactions,
            List<Map<String, Object>> items) {}

    private final OrderRepository orders;
    private final PaymentRepository payments;
    private final PaymentTransactionRepository transactions;
    private final OrderChangeStore changes;
    private final OrderChangeFinancialRequestStore requests;
    private final JdbcTemplate jdbc;
    private final EntityManager em;
    private final OrderWriteContext context;
    private final CaptureConnectionProperties connection;
    private final PayJpProperties provider;
    private PaymentAuthorizationExpiryStore expiries;

    /**
     * Feature135: Spring always injects it; V93 still records a conservative estimate without it.
     */
    @Autowired
    void setAuthorizationExpiries(
            PaymentAuthorizationExpiryStore expiries) {
        this.expiries = expiries;
    }

    private void recordExpiry(Payment next, PayJpPaymentFlowObservation observed) {
        if (expiries != null && observed != null && observed.expiredAt() != null)
            expiries.recordProvider(next.getId(), observed.expiredAt().toInstant());
    }

    public OrderReauthorizationTransactions(
            OrderRepository orders,
            PaymentRepository payments,
            PaymentTransactionRepository transactions,
            OrderChangeStore changes,
            OrderChangeFinancialRequestStore requests,
            JdbcTemplate jdbc,
            EntityManager em,
            OrderWriteContext context,
            CaptureConnectionProperties connection,
            PayJpProperties provider) {
        this.orders = orders;
        this.payments = payments;
        this.transactions = transactions;
        this.changes = changes;
        this.requests = requests;
        this.jdbc = jdbc;
        this.em = em;
        this.context = context;
        this.connection = connection;
        this.provider = provider;
    }

    /**
     * Exact saved target for the existing one-time browser confirmation marker; contains no SDK
     * secret.
     */
    public record BrowserTarget(
            UUID admission,
            UUID operation,
            long order,
            long customer,
            long payment,
            long authorization,
            String flow,
            int amount,
            int revision,
            long operationVersion,
            long controlVersion) {
        @Override
        public String toString() {
            return "OrderEditBrowserTarget[redacted]";
        }
    }

    public Optional<BrowserTarget> prepareOrderEditBrowser(
            long order, long customer, UUID admission) {
        var ids =
                jdbc.queryForList(
                        """
                        select op.id from order_edit_admissions a join orders o on o.id=a.order_id and o.user_id=a.customer_id
                        join order_change_operations op on op.order_id=a.order_id and op.submission_key=a.submission_key
                        where a.id=? and a.order_id=? and a.customer_id=? and a.route='REAUTHORIZE'
                          and a.admission_state='ACCEPTED' and a.closed_at is null and f125_reauth_is_owned(a.order_id,op.id)
                        """,
                        UUID.class,
                        admission,
                        order,
                        customer);
        if (ids.size() != 1) return Optional.empty();
        var data = lock(order, ids.getFirst());
        var op = data.operation();
        jdbc.queryForObject("select f125_execution_assert_basis(?)", Object.class, admission);
        if (!Objects.equals(data.order().getUserId(), customer)
                || !"AUTHORIZING".equals(op.get("state"))
                || op.get("switch_decided_at") != null
                || abortRequested(data)
                || op.get("browser_confirmation_issued_at") != null
                || op.get("new_payment_id") == null
                || expired(data)
                || pastChangeDeadline(data)) return Optional.empty();
        var controls =
                jdbc.queryForList(
                        """
                        select c.version from order_edit_execution_controls c join order_edit_admissions a on a.id=c.admission_id
                        where a.id=? and a.execution_state='RECOVERY_PENDING' and c.active_attempt_id is null
                          and exists(select 1 from order_edit_execution_attempt_results x where x.admission_id=c.admission_id
                            and x.disposition='UNKNOWN' and x.reason_code='REAUTHORIZATION_WAITING'
                            and x.control_version=c.version-1 and x.fencing_token<c.fencing_token)
                        """,
                        Long.class,
                        admission);
        if (controls.size() != 1) return Optional.empty();
        var next = payment(data, number(op, "new_payment_id"));
        var auth = transaction(data, PaymentTransactionPurpose.ORDER_CHANGE_AUTHORIZATION);
        if (next.getStatus() != PaymentStatus.PENDING
                || next.getProviderPaymentId() == null
                || next.getProviderPaymentId().isBlank()
                || payment(data, number(op, "old_payment_id")).getStatus()
                        != PaymentStatus.AUTHORIZED
                || auth.getStatus() != PaymentTransactionStatus.PENDING
                || !validAuthorization(data, auth, next)) return Optional.empty();
        validateBase(data);
        requireHeld(data);
        requireNoPending(data, auth.getId());
        return Optional.of(
                new BrowserTarget(
                        admission,
                        (UUID) op.get("id"),
                        order,
                        customer,
                        next.getId(),
                        auth.getId(),
                        next.getProviderPaymentId(),
                        next.getAmount(),
                        auth.getOrderContentRevision(),
                        number(op, "version"),
                        controls.getFirst()));
    }

    /**
     * Separate from the legacy entry: never accepts a generic operation or creates a financial
     * request.
     */
    public boolean issueOrderEditBrowser(
            BrowserTarget target, PayJpPaymentFlowObservation observed, long observationStarted) {
        if (!freshBrowserObservation(observationStarted)) return false;
        var current =
                prepareOrderEditBrowser(target.order(), target.customer(), target.admission());
        if (current.isEmpty() || !current.get().equals(target)) return false;
        var data = lock(target.order(), target.operation());
        var next = payment(data, target.payment());
        if (!matchesFlow(data, next, observed, true)
                || !"requires_payment_method".equals(observed.status())
                || !freshBrowserObservation(observationStarted)) return false;
        boolean issued =
                jdbc.update(
                                """
                                update order_change_operations set browser_confirmation_issued_at=?,version=version+1,updated_at=?
                                where id=? and order_id=? and version=? and state='AUTHORIZING'
                                  and browser_confirmation_issued_at is null and switch_decided_at is null
                                """,
                                now(),
                                now(),
                                target.operation(),
                                target.order(),
                                target.operationVersion())
                        == 1;
        if (issued)
            TransactionSynchronizationManager
                    .registerSynchronization(
                            new TransactionSynchronization() {
                                @Override
                                public void beforeCommit(boolean readOnly) {
                                    if (!freshBrowserObservation(observationStarted))
                                        throw new IllegalStateException(
                                                "Browser observation expired");
                                }
                            });
        return issued;
    }

    /**
     * Feature139-C: the same one-time confirmation start as the card entry screen, used for a saved
     * card. The caller's record (the saved card update send) is written in this transaction, under
     * the same locks, only when the start was recorded. Nothing here calls PAY.JP.
     */
    public <T> Optional<T> issueOrderEditSavedCard(
            BrowserTarget target,
            PayJpPaymentFlowObservation observed,
            long observationStarted,
            Function<BrowserTarget, T> record) {
        Objects.requireNonNull(record);
        if (!issueOrderEditBrowser(target, observed, observationStarted)) return Optional.empty();
        return Optional.of(Objects.requireNonNull(record.apply(target)));
    }

    private static boolean freshBrowserObservation(long started) {
        long elapsed = System.nanoTime() - started;
        return elapsed >= 0 && elapsed < 5_000_000_000L;
    }

    /** One durable first-confirm screen. Not a provider POST permit and never contains a secret. */
    public View prepareForOrderEdit(
            long orderId,
            UUID operationId,
            OrderEditApplicationPlan.Ownership owner) {
        bridge().canonicalLock(orderId, operationId);
        bridge().requireOwner(orderId, operationId, owner);
        return prepareLocked(orderId, operationId);
    }

    private View prepareLocked(long orderId, UUID operationId) {
        var data = lock(orderId, operationId);
        var op = data.operation();
        if (progressBlocked(data) || !"RESERVED".equals(op.get("state"))) return view(data);
        validateBase(data);
        requireHeld(data);
        if (expired(data)) {
            release(data);
            return view(data);
        }
        // Feature128: no new reauthorization may start at or after the change deadline (not
        // grace_until).
        if (pastChangeDeadline(data)) {
            recordDeadlineClosure(data, "BEFORE_CREATE_REQUEST");
            release(data);
            return view(data);
        }
        requireNoPending(data, null);
        var old = payment(data, number(op, "old_payment_id"));
        if (old.getStatus() != PaymentStatus.AUTHORIZED)
            throw new IllegalStateException("Old authorization is not available");
        int revision = Math.addExact(integer(op, "base_content_revision"), 1);
        String fingerprint = baseFingerprint(data.order());
        var next =
                payments.saveAndFlush(
                        new Payment(
                                data.order(),
                                PaymentProvider.PAYJP,
                                PaymentMethod.CARD,
                                integer(op, "after_amount"),
                                now()));
        var auth =
                transactions.saveAndFlush(
                        PaymentTransaction.forOrderChange(
                                next,
                                PaymentTransactionType.AUTHORIZE,
                                next.getAmount(),
                                revision,
                                UUID.randomUUID().toString(),
                                now(),
                                PaymentTransactionPurpose.ORDER_CHANGE_AUTHORIZATION,
                                operationId));
        jdbc.update(
                "update order_change_operations set new_payment_id=?,base_order_fingerprint=? where"
                    + " id=?",
                next.getId(),
                fingerprint,
                operationId);
        requests.save(
                next.getId(),
                auth.getId(),
                OrderChangeHttpRequest.create(
                        connection.requireIdentity(provider),
                        operationId,
                        orderId,
                        next.getAmount(),
                        auth.getIdempotencyKey()));
        state(data, "AUTHORIZING", null);
        return current(orderId, operationId);
    }

    public View describe(long orderId, UUID operationId) {
        return view(lock(orderId, operationId));
    }

    /**
     * A READY owned cancellation needs a fresh worker owner, not result application from an
     * uncanceled old Flow.
     */
    public boolean hasUnstartedOrderEditOldCancellation(long orderId, UUID operationId) {
        lock(orderId, operationId);
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        """
                        select exists(select 1 from order_change_financial_requests r
                            join order_change_request_dispatches d on d.request_id=r.id
                            where r.operation_id=? and r.order_id=? and r.request_kind='OLD_CANCEL' and d.state='READY')
                        """,
                        Boolean.class,
                        operationId,
                        orderId));
    }

    public View forSnapshot(PaymentOperationSnapshot snapshot) {
        var operations =
                jdbc.queryForList(
                        "select order_change_operation_id from payment_transactions where id=? and"
                            + " payment_id=?",
                        UUID.class,
                        snapshot.transactionId(),
                        snapshot.paymentId());
        if (operations.size() != 1 || operations.getFirst() == null)
            throw new IllegalArgumentException("Missing order change transaction");
        UUID operation = operations.getFirst();
        if (operation == null) throw new IllegalArgumentException("Missing order change operation");
        var data = lock(snapshot.orderId(), operation);
        var target =
                data.transactions().stream()
                        .filter(t -> Objects.equals(t.getId(), snapshot.transactionId()))
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new IllegalArgumentException(
                                                "Order change transaction ownership mismatch"));
        if (target.getPurpose() != snapshot.purpose()
                || target.getTransactionType() != snapshot.type()
                || target.getAmount() != snapshot.amount()
                || target.getPayment().getProvider() != snapshot.provider()
                || target.getPayment().getPaymentMethod() != PaymentMethod.CARD
                || target.getOrderContentRevision() != snapshot.orderContentRevision()
                || !target.getIdempotencyKey().equals(snapshot.idempotencyKey())
                || !Objects.equals(
                        target.getPayment().getProviderPaymentId(), snapshot.providerPaymentId()))
            throw new IllegalArgumentException("Order change snapshot identity mismatch");
        return view(data);
    }

    public View attachFlow(long orderId, UUID operationId, String flowId) {
        var data = lock(orderId, operationId);
        if (terminal(data)) return view(data);
        if (flowId == null || !flowId.matches("pfw_[A-Za-z0-9_-]{1,251}"))
            return review(data, "INVALID_CREATE_RESPONSE");
        var next = payment(data, number(data.operation(), "new_payment_id"));
        if (next.getProviderPaymentId() != null && !next.getProviderPaymentId().equals(flowId))
            return review(data, "FLOW_ID_CONFLICT");
        if (next.getProviderPaymentId() == null) next.setProviderPaymentId(flowId, now());
        em.flush();
        return view(data);
    }

    public View createDispatchUnavailable(long orderId, UUID operationId) {
        var data = lock(orderId, operationId);
        var view = view(data);
        if (progressBlocked(data)
                || view.newFlow() != null
                || data.operation().get("switch_decided_at") != null) return view;
        if (List.of("AUTHORIZING", "AUTH_UNKNOWN").contains(view.state()))
            state(data, "AUTH_UNKNOWN", "CREATE_DISPATCH_UNCONFIRMED");
        return view(data);
    }

    /**
     * CREATE was prepared before the deadline but its single dispatch permit was never consumed;
     * V82 makes that permanent. Nothing is sent; the order edit stops for review with the durable
     * closure evidence and keeps its own failure-closure flow.
     */
    public View createDeadlinePassed(long orderId, UUID operationId) {
        var data = lock(orderId, operationId);
        var op = data.operation();
        var view = view(data);
        if (progressBlocked(data)
                || op.get("switch_decided_at") != null
                || view.newFlow() != null
                || view.createRequest() == null
                || !"AUTHORIZING".equals(op.get("state"))) return view;
        if (!pastChangeDeadline(data))
            throw new IllegalStateException("Order change deadline has not passed");
        if (!List.of("READY")
                .equals(
                        jdbc.queryForList(
                                "select state from order_change_request_dispatches where"
                                    + " request_id=?",
                                String.class,
                                view.createRequest())))
            return review(data, "CREATE_DISPATCH_BLOCKED");
        recordDeadlineClosure(data, "CREATE_NOT_STARTED");
        return review(data, "CREATE_DEADLINE_PASSED");
    }

    /** Feature128 A-2 constants; V83 fixes the same values in the database guards. */
    public static final int SWITCH_CUTOFF_MINUTES = 4, FINAL_DECISION_MINUTES = 5;

    public enum FinalDecisionResult {
        DECIDED,
        ALREADY_DECIDED,
        NOT_DUE,
        SETTLED
    }

    public record FinalDecisionCandidate(long orderId, UUID operationId) {}

    /**
     * Feature156 (V120): an owned change cancelled after its automatic window but before 14:05 is
     * ABORTED while its admission still waits for the Feature130-B closure, which needs a
     * NOT_ADOPTED decision. Same rule as V120's guard.
     */
    private static final String UNWOUND_BEFORE_DECISION =
            """
            o.switch_decided_at is null and o.application_xid is null and exists(select 1 from order_edit_admissions a
              where a.order_id=o.order_id and a.submission_key=o.submission_key and a.route='REAUTHORIZE' and a.admission_state='ACCEPTED'
                and a.closed_at is null and a.execution_state='REVIEW_REQUIRED' and a.reason_code='REAUTHORIZATION_ABORTED'
                and f125_reauth_is_owned(o.order_id,o.id))\
            """;

    private boolean unwoundBeforeDecision(long orderId, UUID operationId) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        "select exists(select 1 from order_change_operations o where o.id=? and"
                            + " o.order_id=? and o.state='ABORTED' and "
                                + UNWOUND_BEFORE_DECISION
                                + ")",
                        Boolean.class,
                        operationId,
                        orderId));
    }

    /**
     * Unresolved operations whose final decision time (deadline+5min, DB clock) has passed. Lookup
     * only.
     */
    public List<FinalDecisionCandidate> finalDecisionCandidates(int limit) {
        if (limit < 1 || limit > 1000)
            throw new IllegalArgumentException("Invalid final decision batch size");
        return jdbc.query(
                """
                select o.order_id,o.id from order_change_operations o
                where (o.state not in ('COMPLETED','ABORTED') or (o.state='ABORTED' and %s))
                  and o.deadline_at+interval '5 minutes'<=timezone('Asia/Tokyo',clock_timestamp())
                  and not exists(select 1 from order_change_final_decisions d where d.operation_id=o.id)
                order by o.deadline_at,o.order_id limit ?
                """
                        .formatted(UNWOUND_BEFORE_DECISION),
                (r, n) -> new FinalDecisionCandidate(r.getLong(1), r.getObject(2, UUID.class)),
                limit);
    }

    /**
     * Irreversible 14:05 decision under the usual Order -> operation -> Payments(id asc) locks with
     * DB time. Idempotent: an operation is decided at most once, and settled operations need no
     * decision. A decided switch is forward-only (LATE_ADOPTION, shipping hold); otherwise the
     * change is NOT_ADOPTED.
     */
    public FinalDecisionResult finalizeAtDeadline(long orderId, UUID operationId) {
        var data = lock(orderId, operationId);
        var op = data.operation();
        var id = (UUID) op.get("id");
        String state = (String) op.get("state");
        boolean unwound = "ABORTED".equals(state) && unwoundBeforeDecision(orderId, id);
        if (List.of("COMPLETED", "ABORTED").contains(state) && !unwound)
            return FinalDecisionResult.SETTLED;
        if (finalDecided(id)) return FinalDecisionResult.ALREADY_DECIDED;
        var deadline = data.order().getChangeDeadlineAt();
        if (deadline == null || now().isBefore(deadline.plusMinutes(FINAL_DECISION_MINUTES)))
            return FinalDecisionResult.NOT_DUE;
        boolean switched = op.get("switch_decided_at") != null;
        // An order edit never returns to the original content at 14:05: its shipping stays held
        // until it is closed.
        String outcome = switched ? "LATE_ADOPTION" : "NOT_ADOPTED", disposition = "HOLD";
        String reason =
                switched
                        ? "SWITCH_INCOMPLETE"
                        : unwound
                                ? "UNWOUND_BEFORE_DECISION"
                                : switch (state) {
                                    case "RESERVED" -> "RESERVATION_UNRELEASED";
                                    case "AUTHORIZING", "REQUIRES_ACTION" ->
                                            "AUTHORIZATION_INCOMPLETE";
                                    case "AUTHORIZED" -> "SWITCH_NOT_DECIDED";
                                    default -> "PAYMENT_STATE_UNRESOLVED";
                                };
        jdbc.update(
                """
                insert into order_change_final_decisions(operation_id,order_id,outcome,shipping_disposition,reason_code,deadline_at,final_at,
                  operation_state,operation_version,switch_decided_at,decided_at)
                values(?,?,?,?,?,?,?,?,?,?,timezone('Asia/Tokyo',clock_timestamp()))
                """,
                id,
                orderId,
                outcome,
                disposition,
                reason,
                deadline,
                deadline.plusMinutes(FINAL_DECISION_MINUTES),
                state,
                op.get("version"),
                op.get("switch_decided_at"));
        return FinalDecisionResult.DECIDED;
    }

    public View failed(
            long orderId, UUID operationId, boolean create, PaymentGatewayErrorCategory category) {
        if (!create) return cancelFailed(orderId, operationId, false, category);
        var data = lock(orderId, operationId);
        if (progressBlocked(data)) return view(data);
        if (create
                && (data.operation().get("switch_decided_at") != null
                        || view(data).newFlow() != null
                        || !List.of("AUTHORIZING", "AUTH_UNKNOWN")
                                .contains(data.operation().get("state")))) return view(data);
        if (!create
                && !List.of("OLD_CANCEL_PENDING", "OLD_CANCEL_UNKNOWN")
                        .contains(data.operation().get("state"))) return view(data);
        if (create
                && category != PaymentGatewayErrorCategory.TRANSPORT_RESULT_UNKNOWN
                && category != PaymentGatewayErrorCategory.IDEMPOTENCY_WAIT_TIMEOUT)
            return review(data, "CREATE_RESULT_UNKNOWN");
        state(data, create ? "AUTH_UNKNOWN" : "OLD_CANCEL_UNKNOWN", null);
        return view(data);
    }

    public View cancelFailed(
            long orderId, UUID operationId, boolean abort, PaymentGatewayErrorCategory category) {
        var data = lock(orderId, operationId);
        if (progressBlocked(data)
                || !(abort
                                ? List.of("ABORTING", "ABORT_UNKNOWN")
                                : List.of("OLD_CANCEL_PENDING", "OLD_CANCEL_UNKNOWN"))
                        .contains(data.operation().get("state"))) return view(data);
        if (category == PaymentGatewayErrorCategory.IDEMPOTENCY_PARAMETER_CONFLICT
                || category == PaymentGatewayErrorCategory.OTHER_HTTP_ERROR) {
            if (abort) return review(data, "ABORT_POST_REJECTED");
            state(data, "OLD_CANCEL_REJECTED", "CANCEL_POST_REJECTED");
            return view(data);
        }
        state(data, abort ? "ABORT_UNKNOWN" : "OLD_CANCEL_UNKNOWN", null);
        return view(data);
    }

    /**
     * Rejection and phase check share one lock/transaction; a stale sender cannot overwrite another
     * caller's progress.
     */
    public View dispatchBlocked(long orderId, UUID operationId, boolean create) {
        var data = lock(orderId, operationId);
        var view = view(data);
        if (progressBlocked(data) || "COMMIT_PENDING".equals(view.state())) return view;
        if (create
                && (view.newFlow() != null
                        || data.operation().get("switch_decided_at") != null
                        || !List.of("AUTHORIZING", "AUTH_UNKNOWN").contains(view.state())))
            return view;
        if (!create
                && !List.of("OLD_CANCEL_PENDING", "OLD_CANCEL_UNKNOWN", "ABORTING", "ABORT_UNKNOWN")
                        .contains(view.state())) return view;
        return review(data, create ? "CREATE_DISPATCH_BLOCKED" : "CANCEL_DISPATCH_BLOCKED");
    }

    public View authorization(
            long orderId, UUID operationId, PayJpPaymentFlowObservation observed) {
        var data = lock(orderId, operationId);
        var op = data.operation();
        if (op.get("abort_flow_closed_at") != null) {
            var next = payment(data, number(op, "new_payment_id"));
            if (!matchesClosedFlowIdentity(data, next, observed)
                    || !validAuthorization(
                            data,
                            transaction(data, PaymentTransactionPurpose.ORDER_CHANGE_AUTHORIZATION),
                            next))
                throw new IllegalArgumentException("Closed Flow authorization identity conflict");
            return view(
                    data); // Stale result: before CREATE OBSERVED or any Payment/transaction
                           // mutation.
        }
        if (terminal(data)) return view(data);
        // Feature143: a cancel may still reach this flow; only the closure (V111) ends the change
        // meanwhile.
        if (closingFlow(data)) return view(data);
        if (abortRequested(data) && op.get("new_payment_id") == null) return view(data);
        var next = payment(data, number(op, "new_payment_id"));
        if (!matchesFlow(data, next, observed, true))
            return review(data, "NEW_FLOW_EVIDENCE_MISMATCH");
        var auth = transaction(data, PaymentTransactionPurpose.ORDER_CHANGE_AUTHORIZATION);
        if (!validAuthorization(data, auth, next))
            return review(data, "AUTHORIZATION_HISTORY_MISMATCH");
        requests.observed(operationId, "CREATE");
        if (abortRequested(data)) {
            // Record confirmed financial success only. Do not advance the operation, cancel, or
            // release.
            if (authorized(observed, next.getAmount())
                    && auth.getStatus() == PaymentTransactionStatus.PENDING) {
                auth.markSucceeded(next.getProviderPaymentId(), now());
                next.markAuthorized(now());
                recordExpiry(next, observed);
            }
            return view(data);
        }
        if (op.get("switch_decided_at") != null) {
            if (!authorized(observed, next.getAmount()))
                return review(data, "DECIDED_NEW_AUTH_UNAVAILABLE");
            return view(
                    data); // A late authorization notification never rewinds the cancel/commit
                           // phase.
        }
        if ("canceled".equals(observed.status())) {
            if (auth.getStatus() == PaymentTransactionStatus.SUCCEEDED)
                return review(data, "ESTABLISHED_AUTH_CANCELED_EXTERNALLY");
            if (auth.getStatus() == PaymentTransactionStatus.PENDING)
                auth.markFailed(
                        next.getProviderPaymentId(), "FLOW_CANCELED", "Flow canceled", now());
            next.markFailed(now());
            release(data);
            return view(data);
        }
        if (authorized(observed, next.getAmount())) {
            if (auth.getStatus() == PaymentTransactionStatus.FAILED)
                return review(data, "AUTHORIZATION_TERMINAL_CONFLICT");
            if (auth.getStatus() == PaymentTransactionStatus.PENDING)
                auth.markSucceeded(next.getProviderPaymentId(), now());
            if (next.getStatus() != PaymentStatus.AUTHORIZED) {
                next.markAuthorized(now());
                recordExpiry(next, observed);
            }
            // Once abort has been requested, authorization events cannot undo that decision.
            if (!List.of("ABORTING", "ABORT_UNKNOWN").contains(op.get("state")))
                state(data, "AUTHORIZED", null);
        } else if (auth.getStatus() != PaymentTransactionStatus.PENDING) {
            return review(data, "AUTHORIZATION_STATE_REGRESSION");
        } else if ("requires_action".equals(observed.status())) {
            if (next.getStatus() != PaymentStatus.REQUIRES_ACTION) next.markRequiresAction(now());
            state(data, "REQUIRES_ACTION", null);
        } else if (List.of("requires_payment_method", "requires_confirmation", "processing")
                .contains(observed.status())) {
            state(data, "AUTHORIZING", null);
            if (expired(data)) return review(data, "UNSETTLED_AUTH_AFTER_GRACE");
        } else return review(data, "UNCONFIRMED_AUTH_STATE");
        return view(data);
    }

    public View decideForOrderEdit(
            long orderId,
            UUID operationId,
            PayJpPaymentFlowObservation newObservation,
            PayJpPaymentFlowObservation oldObservation,
            OrderEditApplicationPlan.Ownership owner) {
        bridge().canonicalLock(orderId, operationId);
        bridge().requireOwner(orderId, operationId, owner);
        return decideLocked(orderId, operationId, newObservation, oldObservation);
    }

    private View decideLocked(
            long orderId,
            UUID operationId,
            PayJpPaymentFlowObservation newObservation,
            PayJpPaymentFlowObservation oldObservation) {
        var data = lock(orderId, operationId);
        var op = data.operation();
        if (progressBlocked(data) || op.get("switch_decided_at") != null) return view(data);
        if (!"AUTHORIZED".equals(op.get("state")))
            throw new IllegalStateException("Authorization is not confirmed");
        validateBase(data);
        requireHeld(data);
        requireNoPending(data, null);
        var next = payment(data, number(op, "new_payment_id"));
        var old = payment(data, number(op, "old_payment_id"));
        if (!matchesFlow(data, next, newObservation, true)
                || !authorized(newObservation, next.getAmount())
                || next.getStatus() != PaymentStatus.AUTHORIZED
                || !validAuthorization(
                        data,
                        transaction(data, PaymentTransactionPurpose.ORDER_CHANGE_AUTHORIZATION),
                        next)
                || transaction(data, PaymentTransactionPurpose.ORDER_CHANGE_AUTHORIZATION)
                                .getStatus()
                        != PaymentTransactionStatus.SUCCEEDED)
            return review(data, "NEW_AUTH_NOT_READY");
        // Feature128: after the switch cutoff (deadline+4min) or a final decision the change is not
        // adopted;
        // the unneeded new authorization is cancelled instead of switching.
        if (expired(data) || switchClosed(data)) return prepareAbort(data, next);
        if (old.getStatus() != PaymentStatus.AUTHORIZED
                || !matchesFlow(data, old, oldObservation, false)
                || !authorized(oldObservation, old.getAmount()))
            return review(data, "OLD_AUTH_NOT_READY");
        if (newObservation.expiredAt() != null
                && !newObservation
                        .expiredAt()
                        .toInstant()
                        .isAfter(
                                now().atZone(ZoneId.of("Asia/Tokyo")).toInstant().plusSeconds(300)))
            return review(data, "NEW_AUTH_EXPIRY_UNCONFIRMED");
        var cancel =
                transactions.saveAndFlush(
                        PaymentTransaction.forOrderChange(
                                old,
                                PaymentTransactionType.CANCEL,
                                old.getAmount(),
                                integer(op, "base_content_revision"),
                                UUID.randomUUID().toString(),
                                now(),
                                PaymentTransactionPurpose.ORDER_CHANGE_OLD_AUTH_CANCEL,
                                operationId));
        if (jdbc.update(
                        "update order_change_operations set"
                            + " switch_decided_at=?,state='OLD_CANCEL_PENDING',version=version+1,updated_at=?"
                            + " where id=? and version=? and switch_decided_at is null and"
                            + " abort_request_id is null",
                        now(),
                        now(),
                        operationId,
                        op.get("version"))
                != 1) throw new IllegalStateException("Old Cancel decision CAS conflict");
        requests.save(
                old.getId(),
                cancel.getId(),
                OrderChangeHttpRequest.cancel(
                        connection.requireIdentity(provider),
                        operationId,
                        orderId,
                        old.getAmount(),
                        cancel.getIdempotencyKey(),
                        old.getProviderPaymentId(),
                        false));
        return current(orderId, operationId);
    }

    private View prepareAbort(Locked data, Payment next) {
        var op = data.operation();
        UUID id = (UUID) op.get("id");
        state(data, "ABORTING", null);
        var cancel =
                transactions.saveAndFlush(
                        PaymentTransaction.forOrderChange(
                                next,
                                PaymentTransactionType.CANCEL,
                                next.getAmount(),
                                integer(op, "base_content_revision"),
                                UUID.randomUUID().toString(),
                                now(),
                                PaymentTransactionPurpose.ORDER_CHANGE_NEW_AUTH_ABORT,
                                id));
        requests.save(
                next.getId(),
                cancel.getId(),
                OrderChangeHttpRequest.cancel(
                        connection.requireIdentity(provider),
                        id,
                        data.order().getId(),
                        next.getAmount(),
                        cancel.getIdempotencyKey(),
                        next.getProviderPaymentId(),
                        true));
        return current(data.order().getId(), id);
    }

    public View cancellation(
            long orderId, UUID operationId, boolean abort, PayJpPaymentFlowObservation observed) {
        var data = lock(orderId, operationId);
        if (progressBlocked(data)) return view(data);
        var op = data.operation();
        var target = payment(data, number(op, abort ? "new_payment_id" : "old_payment_id"));
        if (abort && op.get("switch_decided_at") != null)
            return review(data, "ABORT_AFTER_DECISION");
        if (!abort && op.get("switch_decided_at") == null)
            return review(data, "CANCEL_WITHOUT_DECISION");
        if (!abort
                && Boolean.TRUE.equals(
                        jdbc.queryForObject(
                                """
                                select exists(select 1 from order_change_financial_requests r
                                    join order_change_request_dispatches d on d.request_id=r.id
                                    where r.operation_id=? and r.order_id=? and r.request_kind='OLD_CANCEL' and d.state='READY')
                                """,
                                Boolean.class,
                                operationId,
                                orderId))) {
            if (target.getStatus() == PaymentStatus.AUTHORIZED
                    && matchesFlow(data, target, observed, false)
                    && authorized(observed, target.getAmount())) return view(data);
            return review(data, "UNSTARTED_OLD_CANCEL_FLOW_CONFLICT");
        }
        if (!abort && observed != null && "canceled".equals(observed.status())) {
            if (!matchesOldCancellation(data, target, observed))
                return review(data, "CANCEL_FLOW_EVIDENCE_MISMATCH");
        } else if (!matchesFlow(data, target, observed, abort))
            return review(data, "CANCEL_FLOW_EVIDENCE_MISMATCH");
        requests.observed(operationId, abort ? "NEW_ABORT" : "OLD_CANCEL");
        var cancel =
                transaction(
                        data,
                        abort
                                ? PaymentTransactionPurpose.ORDER_CHANGE_NEW_AUTH_ABORT
                                : PaymentTransactionPurpose.ORDER_CHANGE_OLD_AUTH_CANCEL);
        if (cancel.getStatus() == PaymentTransactionStatus.SUCCEEDED) return view(data);
        if (!"canceled".equals(observed.status())) {
            if (!List.of("MANUAL_REVIEW", "OLD_CANCEL_REJECTED").contains(op.get("state")))
                state(data, abort ? "ABORT_UNKNOWN" : "OLD_CANCEL_UNKNOWN", null);
            return view(data);
        }
        if (cancel.getStatus() == PaymentTransactionStatus.FAILED)
            return review(data, "CANCEL_TERMINAL_CONFLICT");
        if (cancel.getStatus() == PaymentTransactionStatus.PENDING)
            cancel.markSucceeded(target.getProviderPaymentId(), now());
        target.markCancelled(now());
        if (abort) release(data);
        else state(data, "COMMIT_PENDING", null);
        return view(data);
    }

    /**
     * Feature154-D2: every reauthorization belongs to an order edit (Feature125); the legacy route
     * is gone.
     */
    private Locked lock(long orderId, UUID operationId) {
        context.requireCleanWritableReadCommitted();
        if (!bridge().isOwned(orderId, operationId))
            throw new IllegalStateException("Not an order edit reauthorization");
        bridge().canonicalLock(orderId, operationId);
        var order = orders.findByIdForUpdate(orderId).orElseThrow();
        context.refreshWritableOrder(order);
        changes.operation(orderId, operationId).orElseThrow();
        var operation =
                jdbc.queryForMap(
                        "select * from order_change_operations where id=? and order_id=?",
                        operationId,
                        orderId);
        var all = payments.findByOrderIdForUpdate(orderId);
        all.forEach(em::refresh);
        var history = new ArrayList<PaymentTransaction>();
        for (var payment : all) {
            var own = transactions.findByPaymentIdOrderByCreatedAtAscIdAsc(payment.getId());
            own.forEach(em::refresh);
            history.addAll(own);
        }
        var items =
                jdbc.queryForList(
                        "select * from order_change_items where operation_id=? order by"
                            + " order_item_id",
                        operationId);
        return new Locked(order, operation, all, history, items);
    }

    private void validateBase(Locked data) {
        bridge().validateBase(data.order().getId(), (UUID) data.operation().get("id"));
    }

    private void requireHeld(Locked data) {
        bridge().requireHeld(data.order().getId(), (UUID) data.operation().get("id"));
    }

    private void release(Locked data) {
        if (abortRequested(data) || data.operation().get("switch_decided_at") != null)
            throw new IllegalStateException("Operation cannot release reservations");
        // JDBC release proof must see the definitive financial result written by JPA.
        em.flush();
        bridge().release(data.order().getId(), (UUID) data.operation().get("id"));
        state(data, "ABORTED", null);
    }

    private boolean validAuthorization(Locked data, PaymentTransaction auth, Payment next) {
        return auth.getPayment().getId().equals(next.getId())
                && auth.getAmount() == integer(data.operation(), "after_amount")
                && auth.getOrderContentRevision()
                        == Math.addExact(integer(data.operation(), "base_content_revision"), 1)
                && auth.getTransactionType() == PaymentTransactionType.AUTHORIZE
                && Objects.equals(auth.getOrderChangeOperationId(), data.operation().get("id"))
                && (auth.getStatus() != PaymentTransactionStatus.SUCCEEDED
                        || Objects.equals(
                                auth.getProviderTransactionId(), next.getProviderPaymentId()));
    }

    private boolean matchesClosedFlowIdentity(
            Locked data, Payment payment, PayJpPaymentFlowObservation value) {
        var identity = connection.requireIdentity(provider);
        return payment.getProvider() == PaymentProvider.PAYJP
                && payment.getPaymentMethod() == PaymentMethod.CARD
                && value != null
                && Objects.equals(payment.getProviderPaymentId(), value.id())
                && value.amount() != null
                && value.amount() == payment.getAmount()
                && "jpy".equals(value.currency())
                && "manual".equals(value.captureMethod())
                && value.livemode() != null
                && value.livemode() == identity.mode().equals("LIVE")
                && value.metadata() != null
                && Long.toString(data.order().getId()).equals(value.metadata().get("order_id"))
                && data.operation()
                        .get("id")
                        .toString()
                        .equals(value.metadata().get("order_change_operation_id"));
    }

    private boolean matchesOldCancellation(
            Locked data, Payment old, PayJpPaymentFlowObservation observed) {
        var op = data.operation();
        var identity = connection.requireIdentity(provider);
        validateBase(data);
        if (old.getId() != number(op, "old_payment_id")
                || !Objects.equals(old.getOrder().getId(), data.order().getId())
                || old.getProvider() != PaymentProvider.PAYJP
                || old.getPaymentMethod() != PaymentMethod.CARD
                || old.getAmount() != integer(op, "old_authorized_amount")
                || observed.oldCancellationEvidence() == null
                || !observed.oldCancellationEvidence()
                        .matches(old.getProviderPaymentId(), old.getAmount(), identity))
            return false;
        var cancel = transaction(data, PaymentTransactionPurpose.ORDER_CHANGE_OLD_AUTH_CANCEL);
        var requestId = view(data).oldCancelRequest();
        if (requestId == null) return false;
        var saved = requests.find(requestId);
        var request = saved.httpRequest();
        if (saved.paymentId() != old.getId()
                || saved.transactionId() != cancel.getId()
                || !request.operationId().equals(op.get("id"))
                || request.orderId() != data.order().getId()
                || !"OLD_CANCEL".equals(request.kind())
                || !"CANCEL".equals(request.transactionType())
                || request.purpose() != PaymentTransactionPurpose.ORDER_CHANGE_OLD_AUTH_CANCEL
                || request.amount() != old.getAmount()
                || !Objects.equals(request.flowId(), old.getProviderPaymentId())
                || !request.connection().equals(identity)
                || !request.idempotencyKey().equals(cancel.getIdempotencyKey())
                || !Objects.equals(cancel.getPayment().getId(), old.getId())
                || cancel.getAmount() != old.getAmount()
                || cancel.getOrderContentRevision() != integer(op, "base_content_revision"))
            return false;
        if (jdbc.queryForObject(
                        "select count(*) from order_change_request_dispatches where request_id=?"
                            + " and state in ('STARTED','OBSERVED')",
                        Integer.class,
                        requestId)
                != 1) return false;
        if (data.transactions().stream()
                .noneMatch(
                        t ->
                                t.getPayment().getId().equals(old.getId())
                                        && t.getTransactionType()
                                                == PaymentTransactionType.AUTHORIZE
                                        && t.getStatus() == PaymentTransactionStatus.SUCCEEDED
                                        && t.getAmount() == old.getAmount()
                                        && Objects.equals(
                                                t.getProviderTransactionId(),
                                                old.getProviderPaymentId()))) return false;
        return data.transactions().stream()
                .noneMatch(
                        t ->
                                t.getTransactionType() == PaymentTransactionType.CAPTURE
                                        || (t.getStatus() == PaymentTransactionStatus.PENDING
                                                && !t.getId().equals(cancel.getId())));
    }

    private boolean matchesFlow(
            Locked data,
            Payment payment,
            PayJpPaymentFlowObservation value,
            boolean requireMetadata) {
        var identity = connection.requireIdentity(provider);
        return payment.getProvider() == PaymentProvider.PAYJP
                && payment.getPaymentMethod() == PaymentMethod.CARD
                && value != null
                && Objects.equals(payment.getProviderPaymentId(), value.id())
                && value.status() != null
                && value.amount() != null
                && value.amount() == payment.getAmount()
                && "jpy".equals(value.currency())
                && "manual".equals(value.captureMethod())
                && value.livemode() != null
                && value.livemode() == identity.mode().equals("LIVE")
                // Established authorization requires full capturable evidence and a present
                // null/zero received field.
                // Only unconfirmed new Flows may omit received. A canceled Flow needs a present
                // null/zero received field:
                // PAY.JP returns amount_received=null for a canceled authorization (Feature156;
                // seen in test mode).
                && ("requires_capture".equals(value.status())
                        ? value.hasUncapturedAuthorization(payment.getAmount())
                        : value.amountReceived() != null
                                ? value.amountReceived() == 0L
                                : "canceled".equals(value.status())
                                        ? value.amountReceivedPresent()
                                        : requireMetadata
                                                && List.of(
                                                                "requires_payment_method",
                                                                "requires_confirmation",
                                                                "requires_action",
                                                                "processing")
                                                        .contains(value.status()))
                && (!"canceled".equals(value.status())
                        || (value.amountCapturable() != null && value.amountCapturable() == 0L))
                && (!requireMetadata
                        || (value.metadata() != null
                                && Long.toString(data.order().getId())
                                        .equals(value.metadata().get("order_id"))
                                && data.operation()
                                        .get("id")
                                        .toString()
                                        .equals(
                                                value.metadata()
                                                        .get("order_change_operation_id"))));
    }

    private boolean authorized(PayJpPaymentFlowObservation value, int amount) {
        return value != null && value.hasUncapturedAuthorization(amount);
    }

    private void requireNoPending(Locked data, Long except) {
        if (data.transactions().stream()
                .anyMatch(
                        t ->
                                t.getStatus() == PaymentTransactionStatus.PENDING
                                        && !Objects.equals(t.getId(), except)))
            throw new IllegalStateException("Competing financial operation");
    }

    private Payment payment(Locked data, long id) {
        return data.payments().stream().filter(p -> p.getId() == id).findFirst().orElseThrow();
    }

    private PaymentTransaction transaction(Locked data, PaymentTransactionPurpose purpose) {
        var matches =
                data.transactions().stream()
                        .filter(
                                t ->
                                        t.getPurpose() == purpose
                                                && Objects.equals(
                                                        t.getOrderChangeOperationId(),
                                                        data.operation().get("id")))
                        .toList();
        if (matches.size() != 1) throw new IllegalStateException("Ambiguous change transaction");
        return matches.getFirst();
    }

    private View review(Locked data, String reason) {
        state(data, "MANUAL_REVIEW", reason);
        return view(data);
    }

    private void state(Locked data, String state, String reason) {
        if (jdbc.update(
                        "update order_change_operations set"
                            + " state=?,financial_review_reason=?,version=version+1,updated_at=?"
                            + " where id=? and version=?",
                        state,
                        reason,
                        now(),
                        data.operation().get("id"),
                        data.operation().get("version"))
                != 1) throw new IllegalStateException("Operation version conflict");
        data.operation().put("state", state);
        data.operation().put("version", number(data.operation(), "version") + 1);
    }

    private boolean abortRequested(Locked data) {
        return data.operation().get("abort_request_id") != null;
    }

    private boolean progressBlocked(Locked data) {
        return terminal(data) || abortRequested(data) || closingFlow(data);
    }

    /**
     * Decided under the Order lock a closure is requested with. Schemas before V111 cannot contain
     * one.
     */
    private boolean closingFlow(Locked data) {
        if (!Boolean.TRUE.equals(
                jdbc.queryForObject(
                        "select to_regclass('order_change_flow_closures') is not null",
                        Boolean.class))) return false;
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        "select exists(select 1 from order_change_flow_closures where"
                            + " operation_id=? and status in ('REQUESTED','SENDING'))",
                        Boolean.class,
                        data.operation().get("id")));
    }

    private boolean terminal(Locked data) {
        return List.of("COMPLETED", "ABORTED", "MANUAL_REVIEW")
                .contains(data.operation().get("state"));
    }

    private OrderEditReauthorizationBridge bridge() {
        return new OrderEditReauthorizationBridge(jdbc);
    }

    private boolean expired(Locked data) {
        return bridge().expired(data.order().getId(), (UUID) data.operation().get("id"));
    }

    private LocalDateTime now() {
        return orders.findCurrentTimeInTokyo();
    }

    private boolean finalDecided(UUID operationId) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        "select exists(select 1 from order_change_final_decisions where"
                            + " operation_id=?)",
                        Boolean.class,
                        operationId));
    }

    /**
     * The old authorization cancel may be decided only before deadline+4min and never after a final
     * decision (V83).
     */
    private boolean switchClosed(Locked data) {
        var deadline = data.order().getChangeDeadlineAt();
        return deadline == null
                || !now().isBefore(deadline.plusMinutes(SWITCH_CUTOFF_MINUTES))
                || finalDecided((UUID) data.operation().get("id"));
    }

    /**
     * Database time under the caller's locks. An order without a deadline (not formally accepted)
     * fails closed.
     */
    private boolean pastChangeDeadline(Locked data) {
        var deadline = data.order().getChangeDeadlineAt();
        return deadline == null || !now().isBefore(deadline);
    }

    /**
     * Append-only evidence; V82 re-derives the deadline, DB time and financial phase from the
     * locked rows.
     */
    private void recordDeadlineClosure(Locked data, String phase) {
        var op = data.operation();
        jdbc.update(
                """
                insert into order_change_deadline_closures(operation_id,order_id,phase,deadline_at,operation_state,operation_version,closed_at)
                values(?,?,?,?,?,?,timezone('Asia/Tokyo',clock_timestamp()))
                """,
                op.get("id"),
                data.order().getId(),
                phase,
                data.order().getChangeDeadlineAt(),
                op.get("state"),
                op.get("version"));
    }

    private View current(long order, UUID operation) {
        return view(lock(order, operation));
    }

    private View view(Locked data) {
        var op = data.operation();
        var next =
                op.get("new_payment_id") == null
                        ? null
                        : payment(data, number(op, "new_payment_id"));
        var requestRows =
                jdbc.queryForList(
                        "select id,request_kind from order_change_financial_requests where"
                            + " operation_id=?",
                        op.get("id"));
        return new View(
                (UUID) op.get("id"),
                data.order().getId(),
                (String) op.get("state"),
                next == null ? null : next.getId(),
                next == null ? null : next.getProviderPaymentId(),
                payment(data, number(op, "old_payment_id")).getProviderPaymentId(),
                requestId(requestRows, "CREATE"),
                requestId(requestRows, "OLD_CANCEL"),
                requestId(requestRows, "NEW_ABORT"),
                abortRequested(data),
                op.get("abort_flow_closed_at") != null);
    }

    private Long requestId(List<Map<String, Object>> rows, String kind) {
        return rows.stream()
                .filter(r -> kind.equals(r.get("request_kind")))
                .map(r -> number(r, "id"))
                .findFirst()
                .orElse(null);
    }

    private static int integer(Map<String, Object> row, String field) {
        return ((Number) row.get(field)).intValue();
    }

    private static long number(Map<String, Object> row, String field) {
        return ((Number) row.get(field)).longValue();
    }

    private static String baseFingerprint(Order order) {
        try {
            var bytes = new ByteArrayOutputStream();
            var out = new DataOutputStream(bytes);
            out.writeUTF("ec-site/order-change/base/v1");
            out.writeLong(order.getId());
            out.writeLong(order.getUserId());
            out.writeInt(order.getContentRevision());
            out.writeInt(order.getTotalAmount());
            out.writeInt(order.getItemSubtotal());
            out.writeInt(order.getChargeTotal());
            out.writeInt(order.getTaxAmount());
            out.writeLong(order.getActivePaymentId());
            var items =
                    order.getItems().stream()
                            .sorted(Comparator.comparing(OrderItem::getId))
                            .toList();
            out.writeInt(items.size());
            for (var item : items) {
                out.writeUTF(OrderItemSnapshot.from(item).toString());
                out.writeLong(item.getCategoryId());
                out.writeUTF(item.getCategoryName());
            }
            var charges =
                    order.getCharges().stream()
                            .sorted(Comparator.comparing(OrderCharge::getId))
                            .toList();
            out.writeInt(charges.size());
            for (var charge : charges) out.writeUTF(OrderChargeSnapshot.from(charge).toString());
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Cannot fingerprint original order", failure);
        }
    }
}
