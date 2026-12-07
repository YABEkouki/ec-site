package com.example.ecsite.service.flowcancel;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ecsite.payment.CancellationRequest;
import com.example.ecsite.payment.CancellationResult;
import com.example.ecsite.payment.CancellationResultStatus;
import com.example.ecsite.payment.PaymentGatewayErrorCategory;
import com.example.ecsite.payment.PaymentGatewayException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;

/** Feature157-C: how a cancel answer is recorded, for the three Payment Flow cancel automations. */
class FlowCancelSendsTest {

    @Test
    void sendsTheFlowAndKeyAndRecordsACanceledFlowAsAccepted() {
        List<CancellationRequest> sent = new ArrayList<>();
        var answer = FlowCancelSends.send(request -> {
            sent.add(request);
            return new CancellationResult(CancellationResultStatus.CANCELLED, request.providerPaymentId());
        }, "pfw_a", "f157-key");
        assertThat(sent).containsExactly(new CancellationRequest("pfw_a", "f157-key"));
        assertThat(answer).isEqualTo(new FlowCancelSends.Answer(SendStatus.ACCEPTED, null));
    }

    @Test
    void anAnswerThatIsNotCanceledIsAnError() {
        assertThat(FlowCancelSends.send(r -> new CancellationResult(CancellationResultStatus.PENDING, null), "pfw_a", "k"))
                .isEqualTo(new FlowCancelSends.Answer(SendStatus.ERROR, "unexpected_status"));
        assertThat(FlowCancelSends.send(r -> null, "pfw_a", "k"))
                .isEqualTo(new FlowCancelSends.Answer(SendStatus.ERROR, "unexpected_status"));
    }

    @Test
    void anyOtherExceptionLeavesTheAnswerUnknown() {
        assertThat(FlowCancelSends.send(r -> { throw new IllegalStateException("socket closed"); }, "pfw_a", "k"))
                .isEqualTo(new FlowCancelSends.Answer(SendStatus.UNCONFIRMED, null));
    }

    @ParameterizedTest(name = "{0} {1} {2} -> {3}")
    @CsvSource(nullValues = "null", value = {
            "TRANSPORT_RESULT_UNKNOWN, null, null, UNCONFIRMED",
            "OTHER_HTTP_ERROR, 400, invalid_status, REJECTED",
            "OTHER_HTTP_ERROR, 400, payment_flow_not_cancelable, REJECTED",
            "OTHER_HTTP_ERROR, 400, invalid_param, ERROR",
            "OTHER_HTTP_ERROR, 400, null, ERROR",
            "OTHER_HTTP_ERROR, 404, invalid_status, ERROR",
            "SERVER_RESULT_UNKNOWN, 429, null, UNCONFIRMED",
            "SERVER_RESULT_UNKNOWN, 502, null, UNCONFIRMED",
            "SERVER_RESULT_UNKNOWN, 503, null, UNCONFIRMED",
            "SERVER_RESULT_UNKNOWN, 504, null, UNCONFIRMED",
            "IDEMPOTENCY_WAIT_TIMEOUT, 409, null, UNCONFIRMED",
            "OTHER_HTTP_ERROR, 500, server_error, ERROR",
            "IDEMPOTENCY_PARAMETER_CONFLICT, 409, null, ERROR",
    })
    void providerAnswers(PaymentGatewayErrorCategory category, Integer http, String code, SendStatus expected) {
        var failure = new PaymentGatewayException(category, http, code, false);
        assertThat(FlowCancelSends.send(r -> { throw failure; }, "pfw_a", "k"))
                .isEqualTo(new FlowCancelSends.Answer(expected, code));
    }

    @Test
    void onlyCodesTheSendTablesAcceptAreRecorded() {
        assertThat(FlowCancelSends.storableErrorCode("server_error")).isEqualTo("server_error");
        assertThat(FlowCancelSends.storableErrorCode("A".repeat(100))).hasSize(100);
        assertThat(FlowCancelSends.storableErrorCode("A".repeat(101))).isNull();
        assertThat(FlowCancelSends.storableErrorCode("server-error.v2")).isNull();
        assertThat(FlowCancelSends.storableErrorCode("")).isNull();
        assertThat(FlowCancelSends.storableErrorCode(null)).isNull();
        var failure = new PaymentGatewayException(PaymentGatewayErrorCategory.OTHER_HTTP_ERROR, 500, "bad code", false);
        assertThat(FlowCancelSends.send(r -> { throw failure; }, "pfw_a", "k"))
                .isEqualTo(new FlowCancelSends.Answer(SendStatus.ERROR, null));
    }
}
