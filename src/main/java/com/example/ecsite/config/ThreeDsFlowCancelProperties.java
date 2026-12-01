package com.example.ecsite.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Feature153-A: cancelling the PAY.JP Payment Flow of a change withdrawn after a verified 3D Secure failure
 * (docs/feature153/three-ds-flow-cancel.md). Disabled by default because it sends PAY.JP cancels.
 */
@ConfigurationProperties(prefix = "app.three-ds-flow-cancel")
public record ThreeDsFlowCancelProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("5m") Duration fixedDelay,
        @DefaultValue("20") int batchSize) {
    private static final String PREFIX = "app.three-ds-flow-cancel.";

    public ThreeDsFlowCancelProperties {
        if (fixedDelay == null || fixedDelay.compareTo(Duration.ofSeconds(10)) < 0 || fixedDelay.compareTo(Duration.ofHours(24)) > 0)
            throw new IllegalArgumentException(PREFIX + "fixed-delayは10秒以上24時間以下で指定してください");
        if (batchSize < 1 || batchSize > 100)
            throw new IllegalArgumentException(PREFIX + "batch-sizeは1以上100以下で指定してください");
    }
}
