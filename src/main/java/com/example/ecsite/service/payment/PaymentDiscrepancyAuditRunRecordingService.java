package com.example.ecsite.service.payment;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import com.example.ecsite.entity.PaymentDiscrepancyAuditRun;
import com.example.ecsite.entity.PaymentDiscrepancyAuditRunErrorCode;
import com.example.ecsite.entity.PaymentDiscrepancyAuditRunStatus;
import com.example.ecsite.repository.PaymentDiscrepancyAuditRunRepository;

/** Records runs only. Does not execute or retry payment audits. */
@Service
public class PaymentDiscrepancyAuditRunRecordingService {
    private final PaymentDiscrepancyAuditRunRepository repository;
    private final Clock clock;
    // Singleton bean lifetime is the application process lifetime; never generated per run.
    private final String instanceId = UUID.randomUUID().toString();

    public PaymentDiscrepancyAuditRunRecordingService(PaymentDiscrepancyAuditRunRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Long startRun() {
        return repository.save(PaymentDiscrepancyAuditRun.start(instanceId, clock.instant())).getId();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void finishRun(Long runId, Instant finishedAt, PaymentDiscrepancyAuditRunSummary summary) {
        if (runId == null || finishedAt == null || summary == null) {
            throw new IllegalArgumentException("Run ID, finish time and summary are required");
        }
        PaymentDiscrepancyAuditRun run = repository.findForFinish(runId)
                .orElseThrow(() -> new IllegalArgumentException("Audit run not found"));
        run.finish(finishedAt, summary);
    }

    /**
     * Closes RUNNING runs recorded by other processes as FAILED / PROCESS_STOPPED.
     * The application runs as a single process, so a RUNNING run of another instance ID
     * can only be left over from a process that stopped before recording the finish.
     * Payments are not touched and the audit is not run again.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Long> closeRunsOfStoppedProcesses() {
        Instant closedAt = clock.instant();
        List<PaymentDiscrepancyAuditRun> stale = repository.findRunningOfOtherInstancesForClosure(instanceId);
        for (PaymentDiscrepancyAuditRun run : stale) {
            long durationMs = Math.max(0L, Duration.between(run.getStartedAt(), closedAt).toMillis());
            run.finish(closedAt, new PaymentDiscrepancyAuditRunSummary(PaymentDiscrepancyAuditRunStatus.FAILED,
                    null, 0, 0, 0, 0, 0, durationMs, PaymentDiscrepancyAuditRunErrorCode.PROCESS_STOPPED));
        }
        return stale.stream().map(PaymentDiscrepancyAuditRun::getId).toList();
    }
}
