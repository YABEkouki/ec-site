package com.example.ecsite.service.threedsflow;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.example.ecsite.payment.CancellationRequest;
import com.example.ecsite.payment.CancellationResultStatus;
import com.example.ecsite.payment.PaymentFlowState;
import com.example.ecsite.payment.PaymentFlowStatus;
import com.example.ecsite.payment.PaymentGateway;
import com.example.ecsite.payment.PaymentGatewayErrorCategory;
import com.example.ecsite.payment.PaymentGatewayException;
import com.example.ecsite.service.threedsflow.ThreeDsFlowCancellationStore.Cancellation;
import com.example.ecsite.service.threedsflow.ThreeDsFlowCancellationStore.Candidate;
import com.example.ecsite.service.threedsflow.ThreeDsFlowCancellationStore.Send;
import com.example.ecsite.service.threedsflow.ThreeDsFlowCancellationStore.SendStatus;

/**
 * Feature153-A: cancels the PAY.JP Payment Flow of a change the customer withdrew after a verified 3D Secure failure
 * (docs/feature153/three-ds-flow-cancel.md). V80 closes such a change locally only, which leaves the Flow open and a
 * discrepancy the audit can never resolve. The payment stays FAILED; once the Flow reads canceled the audit agrees.
 *
 * Every HTTP call is outside a transaction. A Flow is read before anything is sent, and a cancel is recorded only
 * after the Flow was read as canceled.
 */
@Service
@Transactional(propagation = Propagation.NEVER)
public class ThreeDsFlowCancellationService {
    private static final Logger log = LoggerFactory.getLogger(ThreeDsFlowCancellationService.class);

    public enum Outcome { CANCELED, REJECTED, WAITING, UNREADABLE, UNCONFIRMED, CHANGED }

    /** Waits measured by the database clock. PAY.JP keeps an idempotency key for at least 24 hours. */
    public record Timing(Duration sendAnswerWait, Duration keyLifetime, Duration errorRetryAfter) {
        static final Timing DEFAULT = new Timing(Duration.ofMinutes(2), Duration.ofHours(23), Duration.ofMinutes(10));
    }
    public static final int MAX_AUTOMATIC_SENDS = 5;
    /** PAY.JP answered that the Payment Flow is in a state that cannot be canceled. */
    private static final Set<String> REJECTIONS = Set.of("invalid_status", "payment_flow_not_cancelable");
    /** Flows that may still become, or already are, an authorization of the withdrawn change. */
    private static final Set<PaymentFlowStatus> CANCELLABLE = Set.of(PaymentFlowStatus.REQUIRES_PAYMENT_METHOD,
            PaymentFlowStatus.REQUIRES_CONFIRMATION, PaymentFlowStatus.REQUIRES_ACTION, PaymentFlowStatus.REQUIRES_CAPTURE);

    private final ThreeDsFlowCancellationStore store;
    private final PaymentGateway gateway;
    private final Timing timing;

    @Autowired
    public ThreeDsFlowCancellationService(ThreeDsFlowCancellationStore store, PaymentGateway gateway) {
        this(store, gateway, Timing.DEFAULT);
    }

    /** Tests shorten the waits. */
    public ThreeDsFlowCancellationService(ThreeDsFlowCancellationStore store, PaymentGateway gateway, Timing timing) {
        this.store = store;
        this.gateway = gateway;
        this.timing = timing;
    }

    /** One pass over the oldest candidates. One failure never stops the others. */
    public void cancelDue(int limit) {
        for (Candidate candidate : store.candidates(limit)) {
            try {
                cancel(candidate);
            } catch (RuntimeException failure) {
                log.warn("3D Secure Flow cancellation deferred: orderId={}, paymentId={}, error={}", candidate.orderId(),
                        candidate.paymentId(), failure.getClass().getSimpleName());
            }
        }
    }

    public Outcome cancel(Candidate candidate) {
        Optional<Cancellation> found = store.ensure(candidate);
        if (found.isEmpty()) return Outcome.CHANGED;
        Cancellation cancellation = found.get();
        if (cancellation.status() == ThreeDsFlowCancellationStore.Status.CANCELED) return Outcome.CANCELED;
        Optional<Send> latest = store.latestSend(cancellation.id());
        // A request whose answer may still arrive in another thread is left alone.
        if (latest.isPresent() && latest.get().status() == SendStatus.PENDING
                && !store.sendOlderThan(latest.get().id(), timing.sendAnswerWait())) return Outcome.WAITING;

        Optional<PaymentFlowState> observed = observe(cancellation);
        if (observed.isEmpty()) return logged(cancellation, Outcome.UNREADABLE);
        PaymentFlowStatus status = observed.get().status();
        if (status == PaymentFlowStatus.CANCELED) return canceled(cancellation);
        if (!CANCELLABLE.contains(status)) {
            // processing: decided by PAY.JP shortly. succeeded cannot happen for a manual-capture Flow.
            if (status == PaymentFlowStatus.SUCCEEDED)
                log.warn("3D Secure Flow cancellation found a captured Flow: orderId={}, paymentId={}",
                        cancellation.orderId(), cancellation.paymentId());
            return Outcome.WAITING;
        }
        if (cancellation.status() == ThreeDsFlowCancellationStore.Status.REJECTED) return Outcome.REJECTED;

        Optional<Send> send = next(cancellation, latest);
        if (send.isEmpty()) {
            if (latest.isPresent() && latest.get().status() == SendStatus.REJECTED && store.markRejected(cancellation.id()))
                return logged(cancellation, Outcome.REJECTED);
            return Outcome.WAITING;
        }
        dispatch(cancellation, send.get());
        return settle(cancellation, observe(cancellation));
    }

    /** The same key while its answer is unknown; a new key only after an error answer or after the key's lifetime. */
    private Optional<Send> next(Cancellation cancellation, Optional<Send> latest) {
        if (latest.isEmpty()) return store.newSend(cancellation);
        Send send = latest.get();
        return switch (send.status()) {
            case PENDING, UNCONFIRMED -> {
                if (!store.sendOlderThan(send.id(), timing.keyLifetime())) yield Optional.of(send);
                store.finishSend(send.id(), SendStatus.EXPIRED, null);
                yield store.newSend(cancellation);
            }
            case EXPIRED, ACCEPTED -> automaticSendsLeft(cancellation) ? store.newSend(cancellation) : Optional.empty();
            case ERROR -> automaticSendsLeft(cancellation) && store.sendOlderThan(send.id(), timing.errorRetryAfter())
                    ? store.newSend(cancellation) : Optional.empty();
            case REJECTED -> Optional.empty();
        };
    }

    private boolean automaticSendsLeft(Cancellation cancellation) {
        return store.sends(cancellation.id()).size() < MAX_AUTOMATIC_SENDS;
    }

    private void dispatch(Cancellation cancellation, Send send) {
        SendStatus status;
        String code = null;
        try {
            var result = gateway.cancelWithdrawnChangeFlow(new CancellationRequest(cancellation.flowId(), send.idempotencyKey()));
            boolean canceled = result != null && result.status() == CancellationResultStatus.CANCELLED;
            status = canceled ? SendStatus.ACCEPTED : SendStatus.ERROR;
            if (!canceled) code = "unexpected_status";
        } catch (PaymentGatewayException failure) {
            code = failure.providerErrorCode();
            status = classify(failure);
        } catch (RuntimeException failure) {
            status = SendStatus.UNCONFIRMED;
        }
        store.finishSend(send.id(), status, code);
    }

    private static SendStatus classify(PaymentGatewayException failure) {
        Integer http = failure.httpStatus();
        if (http == null) return SendStatus.UNCONFIRMED;
        if (http == 400 && failure.providerErrorCode() != null && REJECTIONS.contains(failure.providerErrorCode()))
            return SendStatus.REJECTED;
        if (http == 429 || http == 502 || http == 503 || http == 504
                || failure.category() == PaymentGatewayErrorCategory.IDEMPOTENCY_WAIT_TIMEOUT) return SendStatus.UNCONFIRMED;
        return SendStatus.ERROR;
    }

    private Outcome settle(Cancellation cancellation, Optional<PaymentFlowState> observed) {
        if (observed.isPresent() && observed.get().status() == PaymentFlowStatus.CANCELED) return canceled(cancellation);
        boolean rejected = store.latestSend(cancellation.id()).filter(s -> s.status() == SendStatus.REJECTED).isPresent();
        if (rejected && store.markRejected(cancellation.id())) return logged(cancellation, Outcome.REJECTED);
        return logged(cancellation, Outcome.UNCONFIRMED);
    }

    private Outcome canceled(Cancellation cancellation) {
        store.markCanceled(cancellation.id());
        return logged(cancellation, Outcome.CANCELED);
    }

    private Optional<PaymentFlowState> observe(Cancellation cancellation) {
        try {
            PaymentFlowState state = gateway.retrievePaymentFlow(cancellation.flowId());
            if (state == null || state.status() == null || !cancellation.flowId().equals(state.providerPaymentId()))
                return Optional.empty();
            return Optional.of(state);
        } catch (RuntimeException unreadable) {
            return Optional.empty();
        }
    }

    private static Outcome logged(Cancellation cancellation, Outcome outcome) {
        log.info("3D Secure Flow cancellation: outcome={}, cancellationId={}, orderId={}, paymentId={}", outcome,
                cancellation.id(), cancellation.orderId(), cancellation.paymentId());
        return outcome;
    }
}
