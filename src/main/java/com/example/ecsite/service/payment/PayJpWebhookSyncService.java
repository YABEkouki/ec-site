package com.example.ecsite.service.payment;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(propagation = Propagation.NEVER)
public class PayJpWebhookSyncService {

    private final PayJpWebhookAuthorizationSyncService authorizationSyncService;
    private final PayJpWebhookCaptureSyncService captureSyncService;
    private final PayJpWebhookCancellationSyncService cancellationSyncService;

    public PayJpWebhookSyncService(
            PayJpWebhookAuthorizationSyncService authorizationSyncService,
            PayJpWebhookCaptureSyncService captureSyncService,
            PayJpWebhookCancellationSyncService cancellationSyncService) {

        this.authorizationSyncService = authorizationSyncService;
        this.captureSyncService = captureSyncService;
        this.cancellationSyncService = cancellationSyncService;
    }

    public void synchronize(
            String eventType,
            String providerPaymentId) {

        switch (eventType) {

            case "payment_flow.succeeded" ->
                captureSyncService.synchronize(providerPaymentId);

            case "payment_flow.canceled" -> {
                // Feature135-B2: without a pending Cancel, a canceled Flow settles a pending shipment capture as FAILED.
                if (cancellationSyncService.synchronize(providerPaymentId) == PaymentSynchronizationOutcome.SKIPPED)
                    captureSyncService.synchronize(providerPaymentId);
            }

            default ->
                authorizationSyncService.synchronize(
                        eventType,
                        providerPaymentId);
        }
    }
}
