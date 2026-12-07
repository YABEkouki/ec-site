package com.example.ecsite.service.payment;

import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Feature154-C1: the legacy reserved-increase expiry is gone with the legacy increase; only reconciliation remains. */
@Component
@ConditionalOnProperty(
        prefix = "app.payment.reconciliation",
        name = "enabled",
        havingValue = "true")
public class PaymentReconciliationScheduler {

    private final PaymentReconciliationService reconciliationService;

    public PaymentReconciliationScheduler(PaymentReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @Scheduled(
            fixedDelayString = "${app.payment.reconciliation.fixed-delay}")
    public void reconcile() {
        try{reconciliationService.reconcilePendingTransactions();}
        catch(RuntimeException failure){LoggerFactory.getLogger(getClass()).warn("Payment reconciliation scan deferred");}
    }
}
