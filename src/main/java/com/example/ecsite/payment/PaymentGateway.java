package com.example.ecsite.payment;

import com.example.ecsite.payment.capture.CaptureHttpRequest;
import com.example.ecsite.payment.orderchange.OrderChangeRequestSender;
import com.example.ecsite.payment.orderchange.ThreeDsFailureEvidence;
import com.example.ecsite.payment.payjp.ExpiredFlowObservation;
import com.example.ecsite.payment.payjp.OrderAuthorizationObservation;
import com.example.ecsite.payment.payjp.PayJpPaymentFlowObservation;

public interface PaymentGateway {
    /** GET-only strict 3DS failure proof; never an authorization to cancel or Capture. */
    default ThreeDsFailureEvidence.Observation observeOrderEditFailure(
            ThreeDsFailureEvidence.Context context,
            ThreeDsFailureEvidence.LocalFacts local) {
        throw new UnsupportedOperationException("Order edit failure observation is not supported");
    }
    /** Internal Feature125 enrollment GET only; no financial execution permission. */
    default OrderAuthorizationObservation observeOrderAuthorization(
            OrderAuthorizationObservation.Expected expected) {
        throw new UnsupportedOperationException("Order authorization observation is not supported");
    }


    /** Feature144: GET only, for a new Payment Flow that may have been canceled by its expiry. */
    default ExpiredFlowObservation observeExpiredFlow(String flowId) {
        throw new UnsupportedOperationException("Expired flow observation is not supported");
    }

    default PayJpPaymentFlowObservation observeOrderChangeFlow(String flowId) {
        throw new UnsupportedOperationException("Order change observation is not supported");
    }
    default PayJpPaymentFlowObservation sendOrderChangeRequest(
            OrderChangeRequestSender.Dispatch dispatch) {
        throw new UnsupportedOperationException("Order change transport is not supported");
    }

    AuthorizationPreparation prepareAuthorization(AuthorizationRequest request);

    AuthorizationRecovery retrieveAuthorization(String providerPaymentId);

    PaymentFlowState retrievePaymentFlow(String providerPaymentId);

    CancellationResult cancelAuthorization(CancellationRequest request);

    /** Feature142-A: cancels the Payment Flow of a checkout that was never completed. A success is confirmed by a GET. */
    default CancellationResult cancelUnpaidCheckout(CancellationRequest request) {
        throw new UnsupportedOperationException("Unpaid checkout cancellation is not supported");
    }

    /** Feature153-A: cancels the Payment Flow of a change withdrawn after a 3D Secure failure. A success is confirmed by a GET. */
    default CancellationResult cancelWithdrawnChangeFlow(CancellationRequest request) {
        throw new UnsupportedOperationException("Withdrawn change Flow cancellation is not supported");
    }

    CaptureResult capture(CaptureHttpRequest request);
}
