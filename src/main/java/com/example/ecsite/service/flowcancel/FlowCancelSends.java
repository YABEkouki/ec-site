package com.example.ecsite.service.flowcancel;

import com.example.ecsite.payment.CancellationRequest;
import com.example.ecsite.payment.CancellationResult;
import com.example.ecsite.payment.CancellationResultStatus;
import com.example.ecsite.payment.PaymentGatewayErrorCategory;
import com.example.ecsite.payment.PaymentGatewayException;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.Set;
import java.util.function.Function;

/**
 * Feature157-C: the parts of sending a PAY.JP Payment Flow cancel that the unpaid order closure, the order change flow
 * closure and the 3D Secure Flow cancellation share. Which Flow to cancel, when, and what follows a canceled Flow stay
 * with each of them.
 */
public final class FlowCancelSends {
    /** Automatic sends of one closure or cancellation. */
    public static final int MAX_AUTOMATIC_SENDS = 5;

    /** PAY.JP answered that the Payment Flow is in a state that cannot be canceled. */
    private static final Set<String> REJECTIONS = Set.of("invalid_status", "payment_flow_not_cancelable");

    /** The error codes the send tables accept (V110, V111, V119). */
    private static final String STORABLE_ERROR_CODE = "[A-Za-z0-9_]{1,100}";

    /** The answer to record; errorCode is null or storable. */
    public record Answer(SendStatus status, String errorCode) {
        public Answer {
            errorCode = storableErrorCode(errorCode);
        }
    }

    private FlowCancelSends() {}

    /**
     * Sends one cancel with the send's key. Never throws: an exception is an answer too. The caller records the answer
     * and must not be in a transaction.
     */
    public static Answer send(Function<CancellationRequest, CancellationResult> cancel, String flowId, String idempotencyKey) {
        try {
            CancellationResult result = cancel.apply(new CancellationRequest(flowId, idempotencyKey));
            return result != null && result.status() == CancellationResultStatus.CANCELLED
                    ? new Answer(SendStatus.ACCEPTED, null)
                    : new Answer(SendStatus.ERROR, "unexpected_status");
        } catch (PaymentGatewayException failure) {
            return new Answer(classify(failure), failure.providerErrorCode());
        } catch (RuntimeException failure) {
            return new Answer(SendStatus.UNCONFIRMED, null);
        }
    }

    static SendStatus classify(PaymentGatewayException failure) {
        Integer http = failure.httpStatus();
        if (http == null) return SendStatus.UNCONFIRMED;
        if (http == 400 && failure.providerErrorCode() != null && REJECTIONS.contains(failure.providerErrorCode()))
            return SendStatus.REJECTED;
        if (http == 429 || http == 502 || http == 503 || http == 504
                || failure.category() == PaymentGatewayErrorCategory.IDEMPOTENCY_WAIT_TIMEOUT) return SendStatus.UNCONFIRMED;
        return SendStatus.ERROR;
    }

    /** Null unless the code fits the send tables' check; a provider code that does not fit is not recorded. */
    public static String storableErrorCode(String code) {
        return code != null && code.matches(STORABLE_ERROR_CODE) ? code : null;
    }

    /** Whether a row's timestamp is at least {@code age} old by the database clock (Asia/Tokyo, as the rows are). */
    public static boolean olderThan(JdbcTemplate jdbc, String table, String column, long id, Duration age) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select " + column + " <= timezone('Asia/Tokyo', clock_timestamp()) "
                + "- ?::interval from " + table + " where id=?", Boolean.class, interval(age), id));
    }

    /** A PostgreSQL interval literal. */
    public static String interval(Duration value) {
        return value.toMillis() + " milliseconds";
    }
}
