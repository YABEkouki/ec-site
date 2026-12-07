package com.example.ecsite.service.changeclosure;

import com.example.ecsite.payment.PaymentGateway;
import com.example.ecsite.payment.payjp.PayJpPaymentFlowObservation;
import com.example.ecsite.service.orderchange.OrderReauthorizationService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Feature156-C: an owned order change whose sent new-authorization cancel stopped in MANUAL_REVIEW
 * (CANCEL_FLOW_EVIDENCE_MISMATCH) although PAY.JP canceled the flow (docs/feature156/after-window-continuation.md, ch.10-11).
 *
 * Nothing is sent to PAY.JP. The new Payment Flow is read outside any transaction and must be canceled with nothing
 * received or capturable. V121 (f156_confirm_abort) then re-checks every condition under the Feature125 locks, records the
 * proof and returns the change to ABORT_UNKNOWN. The existing GET-only reconciliation finishes it right away (or on its
 * next run): cancel observed, stock returned, ABORTED; the admission is closed after the 14:05 decision as any other
 * unwound change.
 */
@Service
@Transactional(propagation = Propagation.NEVER)
public class AbortCancelConfirmationService {
    private static final Logger log = LoggerFactory.getLogger(AbortCancelConfirmationService.class);

    /** NOT_CANCELED: PAY.JP does not report the new authorization as canceled; nothing was written. */
    public enum Outcome { CONFIRMED, NOT_CANCELED, UNREADABLE, CHANGED }

    public record Confirmation(UUID operationId, String requestedBy, String note, String canceledAt,
            LocalDateTime recordedAt, String operationState) {}

    private final JdbcTemplate jdbc;
    private final PaymentGateway gateway;
    private final Supplier<OrderReauthorizationService> reauthorization;
    private final TransactionTemplate tx;

    @Autowired
    public AbortCancelConfirmationService(JdbcTemplate jdbc, PaymentGateway gateway,
            ObjectProvider<OrderReauthorizationService> reauthorization, PlatformTransactionManager transactions) {
        this(jdbc, gateway, (Supplier<OrderReauthorizationService>) reauthorization::getObject, transactions);
    }

    public AbortCancelConfirmationService(JdbcTemplate jdbc, PaymentGateway gateway,
            Supplier<OrderReauthorizationService> reauthorization, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.gateway = gateway;
        this.reauthorization = reauthorization;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** The change of an order the administrator may confirm. */
    public Optional<UUID> confirmableOperation(long orderId) {
        return jdbc.query("select id from order_change_operations where order_id=? and execution_route='REAUTHORIZE' "
                + "and state='MANUAL_REVIEW' and financial_review_reason='CANCEL_FLOW_EVIDENCE_MISMATCH' and f156_abort_confirmable(id) order by id",
                (r, n) -> r.getObject(1, UUID.class), orderId).stream().findFirst();
    }

    public List<Confirmation> forOrder(long orderId) {
        return jdbc.query("select x.operation_id,x.requested_by_username,x.internal_note,x.observation->>'canceledAt',"
                + "timezone('Asia/Tokyo',x.recorded_at),op.state from order_change_abort_confirmations x "
                + "join order_change_operations op on op.id=x.operation_id where x.order_id=? order by x.recorded_at desc",
                (r, n) -> new Confirmation(r.getObject(1, UUID.class), r.getString(2), r.getString(3), r.getString(4),
                        r.getObject(5, LocalDateTime.class), r.getString(6)), orderId);
    }

    public Outcome confirm(long orderId, long accountId, String username, String note) {
        UUID operation = confirmableOperation(orderId).orElseThrow(() -> new ChangeFlowClosureException(
                "この注文には、取消済みの確認で終了できる注文変更がありません。注文変更の状態と、一括編集の稼働状態（Feature125）をご確認ください。"));
        String flow = jdbc.queryForObject("select p.provider_payment_id from order_change_operations op join payments p "
                + "on p.id=op.new_payment_id and p.order_id=op.order_id where op.id=?", String.class, operation);
        PayJpPaymentFlowObservation observed;
        try {
            observed = gateway.observeOrderChangeFlow(flow);
        } catch (RuntimeException unreadable) {
            return logged(orderId, Outcome.UNREADABLE);
        }
        if (observed == null || !flow.equals(observed.id())) return logged(orderId, Outcome.UNREADABLE);
        if (!canceled(observed)) return logged(orderId, Outcome.NOT_CANCELED);
        try {
            // false: another administrator confirmed this change first.
            tx.execute(s -> jdbc.queryForObject("select f156_confirm_abort(?,?::jsonb,?,?,?)", Boolean.class,
                    operation, evidence(observed), accountId, username, note));
        } catch (DataAccessException refused) {
            log.warn("Abort cancel was not confirmed: orderId={}, operationId={}", orderId, operation);
            return logged(orderId, Outcome.CHANGED);
        }
        // The existing GET-only path records the observed cancel and returns the stock. If it cannot finish now, the
        // payment reconciliation and the Feature156 after-window work finish it later; nothing is sent again.
        try {
            var view = reauthorization.get().reconcile(orderId, operation);
            log.info("Abort cancel confirmed: orderId={}, operationId={}, state={}", orderId, operation, view.state());
        } catch (RuntimeException deferred) {
            log.warn("Abort cancel confirmed; observation deferred: orderId={}, operationId={}", orderId, operation);
        }
        return logged(orderId, Outcome.CONFIRMED);
    }

    /** Canceled with nothing capturable and a present null/0 received amount (PAY.JP returns null). */
    static boolean canceled(PayJpPaymentFlowObservation flow) {
        return "canceled".equals(flow.status()) && flow.amountCapturable() != null && flow.amountCapturable() == 0L
                && flow.amountReceivedPresent() && (flow.amountReceived() == null || flow.amountReceived() == 0L)
                && flow.canceledAt() != null;
    }

    /** The reduced document V121 checks; no card data and no response body. */
    private static String evidence(PayJpPaymentFlowObservation flow) {
        var metadata = flow.metadata();
        var document = new LinkedHashMap<String, Object>();
        document.put("flow", flow.id());
        document.put("status", flow.status());
        document.put("amount", flow.amount());
        document.put("amountReceived", flow.amountReceived());
        document.put("amountCapturable", flow.amountCapturable());
        document.put("currency", flow.currency());
        document.put("captureMethod", flow.captureMethod());
        document.put("livemode", flow.livemode());
        document.put("canceledAt", flow.canceledAt().toString());
        document.put("order", metadata == null ? null : metadata.get("order_id"));
        document.put("operation", metadata == null ? null : metadata.get("order_change_operation_id"));
        return JsonMapper.builder().build().writeValueAsString(document);
    }

    private static Outcome logged(long orderId, Outcome outcome) {
        log.info("Abort cancel confirmation: outcome={}, orderId={}", outcome, orderId);
        return outcome;
    }
}
