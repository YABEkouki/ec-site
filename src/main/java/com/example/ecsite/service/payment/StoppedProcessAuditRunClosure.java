package com.example.ecsite.service.payment;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * At start, closes audit runs left RUNNING by a process that stopped (crash, freeze, power loss).
 * A failure here only leaves the rows RUNNING; the LONG_RUNNING warning still reports them.
 */
@Component
public class StoppedProcessAuditRunClosure {
    private static final Logger log = LoggerFactory.getLogger(StoppedProcessAuditRunClosure.class);
    private final PaymentDiscrepancyAuditRunRecordingService recordingService;

    public StoppedProcessAuditRunClosure(PaymentDiscrepancyAuditRunRecordingService recordingService) {
        this.recordingService = recordingService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void closeAtStart() {
        List<Long> closed;
        try {
            closed = recordingService.closeRunsOfStoppedProcesses();
        } catch (RuntimeException failure) {
            log.error("Failed to close payment discrepancy audit runs of stopped processes: exceptionType={}",
                    failure.getClass().getName());
            return;
        }
        if (!closed.isEmpty()) {
            log.warn("Closed payment discrepancy audit runs left RUNNING by a stopped process as FAILED "
                    + "(PROCESS_STOPPED): count={}, runIds={}", closed.size(), closed);
        }
    }
}
