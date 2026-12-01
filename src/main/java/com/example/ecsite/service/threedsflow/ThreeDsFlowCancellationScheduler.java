package com.example.ecsite.service.threedsflow;

import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.example.ecsite.config.ThreeDsFlowCancelProperties;

/** Feature153-A: disabled unless app.three-ds-flow-cancel.enabled=true. Sends PAY.JP cancels. */
@Component
@ConditionalOnProperty(prefix = "app.three-ds-flow-cancel", name = "enabled", havingValue = "true")
public class ThreeDsFlowCancellationScheduler {
    private final ThreeDsFlowCancellationService service;
    private final ThreeDsFlowCancelProperties properties;

    public ThreeDsFlowCancellationScheduler(ThreeDsFlowCancellationService service, ThreeDsFlowCancelProperties properties) {
        this.service = service;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${app.three-ds-flow-cancel.fixed-delay:5m}")
    public void cancelDue() {
        try {
            service.cancelDue(properties.batchSize());
        } catch (RuntimeException failure) {
            LoggerFactory.getLogger(getClass()).warn("3D Secure Flow cancellation pass deferred. error={}",
                    failure.getClass().getSimpleName());
        }
    }
}
