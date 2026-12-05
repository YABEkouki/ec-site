package com.example.ecsite.service.flowcancel;

/**
 * Feature157-C: the state of one PAY.JP cancel request, shared by the unpaid order closure (V110), the order change
 * flow closure (V111) and the 3D Secure Flow cancellation (V119). The names are the values their send tables check.
 */
public enum SendStatus {
    /** Recorded before the request; the answer is not known yet. */
    PENDING,
    /** PAY.JP answered that the Flow was canceled. */
    ACCEPTED,
    /** PAY.JP answered that the Flow cannot be canceled. */
    REJECTED,
    /** No answer, or an answer that may change: sent again with the same key. */
    UNCONFIRMED,
    /** An error answer: sent again only with a new key. */
    ERROR,
    /** The key outlived its lifetime before the answer was known. */
    EXPIRED
}
