package com.example.ecsite.payment;

public interface PaymentGateway {
    /** GET-only strict 3DS failure proof; never an authorization to cancel or Capture. */
    default com.example.ecsite.payment.orderchange.ThreeDsFailureEvidence.Observation observeOrderEditFailure(
            com.example.ecsite.payment.orderchange.ThreeDsFailureEvidence.Context context,
            com.example.ecsite.payment.orderchange.ThreeDsFailureEvidence.LocalFacts local) {
        throw new UnsupportedOperationException("Order edit failure observation is not supported");
    }
    /** Internal Feature125 enrollment GET only; no financial execution permission. */
    default com.example.ecsite.payment.payjp.OrderAuthorizationObservation observeOrderAuthorization(
            com.example.ecsite.payment.payjp.OrderAuthorizationObservation.Expected expected) {
        throw new UnsupportedOperationException("Order authorization observation is not supported");
    }


    /** Trusted GET-only authorization observation for internal NEW_ABORT preparation. */
    default com.example.ecsite.payment.payjp.AbortPreparationObservation observeAbortPreparation(
            com.example.ecsite.service.orderchange.NewFlowClosureControl.Expected expected){
        throw new UnsupportedOperationException("Abort preparation observation is not supported");
    }

    /** Trusted GET-only observation of the saved old authorization. */
    default com.example.ecsite.payment.payjp.OldAuthorizationObservation observeOldAuthorization(
            com.example.ecsite.payment.payjp.OldAuthorizationObservation.Expected expected){
        throw new UnsupportedOperationException("Old authorization observation is not supported");
    }

    /** Internal GET-only closure observation, disconnected from result writers. */
    default com.example.ecsite.payment.payjp.NewFlowClosureObservation observeNewFlowClosure(
            com.example.ecsite.service.orderchange.NewFlowClosureControl.Expected expected){
        throw new UnsupportedOperationException("New Flow closure observation is not supported");
    }

    /** Explicit internal GET-only assessment. No financial sender or automatic worker is connected. */
    default com.example.ecsite.payment.payjp.NewFlowClosureObservation.Assessment assessNewFlowClosure(
            com.example.ecsite.service.orderchange.NewFlowClosureControl.Expected expected){
        throw new UnsupportedOperationException("New Flow closure assessment is not supported");
    }

    /** Dedicated opaque one-use token only. A response never establishes financial closure. */
    default void sendRequestedAbort(com.example.ecsite.service.orderchange.RequestedAbortDispatchControl.Dispatch dispatch){
        throw new UnsupportedOperationException("Requested abort transport is not supported");
    }
    /** Internal NEW_ABORT GET only; no dispatch or financial state mutation. */
    default com.example.ecsite.payment.payjp.RequestedAbortObservation observeRequestedAbort(
            com.example.ecsite.payment.payjp.RequestedAbortObservation.Expected expected){
        throw new UnsupportedOperationException("Requested abort observation is not supported");
    }

    /** Feature144: GET only, for a new Payment Flow that may have been canceled by its expiry. */
    default com.example.ecsite.payment.payjp.ExpiredFlowObservation observeExpiredFlow(String flowId) {
        throw new UnsupportedOperationException("Expired flow observation is not supported");
    }

    default com.example.ecsite.payment.payjp.PayJpPaymentFlowObservation observeOrderChangeFlow(String flowId) {
        throw new UnsupportedOperationException("Order change observation is not supported");
    }
    default com.example.ecsite.payment.payjp.PayJpPaymentFlowObservation sendOrderChangeRequest(
            com.example.ecsite.payment.orderchange.OrderChangeRequestSender.Dispatch dispatch) {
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

    CaptureResult capture(com.example.ecsite.payment.capture.CaptureHttpRequest request);
}
