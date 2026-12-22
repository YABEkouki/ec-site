package com.example.ecsite.service.operations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Feature183: watches the state warnings of /admin/operations ({@link OperationsStatusService.Alert}) so nobody has to
 * open the page to notice them. A new alert is logged once at ERROR (the staging CloudWatch ERROR alarm mails it), an
 * alert still active after {@code remind-after} is logged at ERROR again, and a cleared alert is logged at INFO.
 * Only reads the database. The memory is per process, so a restart logs every active alert again (on purpose: after a
 * database restart the Feature125 approval is lost and the next app start reports it).
 */
@Component
@ConditionalOnProperty(prefix = "app.operations-alert", name = "enabled", havingValue = "true", matchIfMissing = true)
public class OperationsAlertWatch {
    private static final Logger log = LoggerFactory.getLogger(OperationsAlertWatch.class);

    private record Seen(Instant since, Instant lastLogged) {}

    private final OperationsStatusService status;
    private final Clock clock;
    private final Duration remindAfter;
    private final Map<String, Seen> active = new LinkedHashMap<>();

    public OperationsAlertWatch(OperationsStatusService status, Clock clock,
            @Value("${app.operations-alert.remind-after:24h}") Duration remindAfter) {
        this.status = status;
        this.clock = clock;
        this.remindAfter = remindAfter;
    }

    @Scheduled(initialDelayString = "${app.operations-alert.initial-delay:1m}",
            fixedDelayString = "${app.operations-alert.fixed-delay:5m}")
    public synchronized void check() {
        OperationsStatusService.Status read;
        try {
            read = status.read();
        } catch (RuntimeException failure) {
            // The database being down is reported by /health; keep what is known and try again next pass.
            log.warn("OPERATIONS_ALERT check deferred: error={}", failure.getClass().getSimpleName());
            return;
        }
        Instant now = clock.instant();
        var current = new HashSet<String>();
        for (OperationsStatusService.Alert alert : read.alerts()) {
            current.add(alert.key());
            Seen seen = active.get(alert.key());
            if (seen == null) {
                log.error("OPERATIONS_ALERT key={} {}", alert.key(), alert.message());
                active.put(alert.key(), new Seen(now, now));
            } else if (!now.isBefore(seen.lastLogged().plus(remindAfter))) {
                log.error("OPERATIONS_ALERT key={} still active since {} {}", alert.key(), local(seen.since()), alert.message());
                active.put(alert.key(), new Seen(seen.since(), now));
            }
        }
        var cleared = active.keySet().iterator();
        while (cleared.hasNext()) {
            String key = cleared.next();
            if (current.contains(key)) continue;
            log.info("OPERATIONS_ALERT_CLEARED key={} since={}", key, local(active.get(key).since()));
            cleared.remove();
        }
    }

    /** Asia/Tokyo (the Clock bean's zone) to the second, e.g. 2026-12-22T20:42:13+09:00. */
    private OffsetDateTime local(Instant instant) {
        return instant.truncatedTo(ChronoUnit.SECONDS).atZone(clock.getZone()).toOffsetDateTime();
    }
}
