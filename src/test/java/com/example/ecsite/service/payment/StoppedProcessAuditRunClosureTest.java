package com.example.ecsite.service.payment;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class StoppedProcessAuditRunClosureTest {
    private final PaymentDiscrepancyAuditRunRecordingService recording = mock(PaymentDiscrepancyAuditRunRecordingService.class);
    private final StoppedProcessAuditRunClosure closure = new StoppedProcessAuditRunClosure(recording);

    @Test void closesOnceAtStart() {
        when(recording.closeRunsOfStoppedProcesses()).thenReturn(List.of(1492L));
        closure.closeAtStart();
        verify(recording, times(1)).closeRunsOfStoppedProcesses();
    }

    @Test void databaseFailureDoesNotStopTheApplication() {
        when(recording.closeRunsOfStoppedProcesses()).thenThrow(new IllegalStateException("db down"));
        assertThatCode(closure::closeAtStart).doesNotThrowAnyException();
    }
}
