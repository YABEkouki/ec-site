package com.example.ecsite.service.warehouse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import com.example.ecsite.repository.OrderRepository;
import com.example.ecsite.service.calendar.BusinessDaysReader;
import com.example.ecsite.service.order.evidence.OrderEditNotAdoptedReconciliationService;
import com.example.ecsite.service.orderchange.OrderChangeFinalDecisionService;
import com.example.ecsite.service.warehouse.WarehouseExportBatchStore.Batch;
import com.example.ecsite.service.warehouse.WarehouseExportBatchStore.State;

/** Feature159: before judging any order, the 14:05 export records the final decisions and then closes the
 * bulk order edits unwound before 14:05, so those orders are exported the same day. */
class WarehouseExportRunnerOrderTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 4);
    private final WarehouseExportBatchStore batches = mock(WarehouseExportBatchStore.class);
    private final WarehouseExportService exports = mock(WarehouseExportService.class);
    private final WarehouseExportHoldStore holds = mock(WarehouseExportHoldStore.class);
    private final OrderChangeFinalDecisionService decisions = mock(OrderChangeFinalDecisionService.class);
    private final OrderEditNotAdoptedReconciliationService closures = mock(OrderEditNotAdoptedReconciliationService.class);
    private final OrderRepository orders = mock(OrderRepository.class);
    private final WarehouseExportRunner runner = new WarehouseExportRunner(batches, exports, holds, decisions, closures,
            orders, mock(BusinessDaysReader.class), "2026-12-01", 100);

    @BeforeEach void openBatch() {
        var open = new Batch(3416, DAY, State.OPEN, DAY.atTime(14, 5), null, null);
        when(orders.findCurrentTimeInTokyo()).thenReturn(LocalDateTime.of(2026, 12, 4, 14, 5, 50));
        when(batches.findRegular(DAY)).thenReturn(Optional.of(open));
        when(batches.openOrGet(DAY)).thenReturn(open);
        when(batches.candidates(eq(DAY), any(), eq(0L), anyInt())).thenReturn(List.of(4L));
        when(batches.candidates(eq(DAY), any(), eq(4L), anyInt())).thenReturn(List.of());
        when(exports.export(anyLong(), anyLong())).thenReturn(new WarehouseExportService.Outcome(null, null));
        when(batches.seal(3416)).thenReturn(new Batch(3416, DAY, State.SEALED, DAY.atTime(14, 5), DAY.atTime(14, 5, 52), 1));
    }

    @Test void closesUnwoundEditsAfterTheFinalDecisionsAndBeforeAnyOrderIsJudged() {
        assertThat(runner.run(DAY).status()).isEqualTo(WarehouseExportRunner.Status.SEALED);
        InOrder order = inOrder(decisions, closures, exports, batches);
        order.verify(decisions).finalizeDue(1000);
        order.verify(closures).closeUnwoundDue(1000);
        order.verify(exports).export(3416, 4);
        order.verify(batches).seal(3416);
        verify(closures, never()).reconcileDue(anyInt());  // the pass that may contact PAY.JP stays with its scheduler
    }

    @Test void aFailedClosureDoesNotStopTheExport() {
        when(closures.closeUnwoundDue(anyInt())).thenThrow(new IllegalStateException("runtime stopped"));
        assertThat(runner.run(DAY).status()).isEqualTo(WarehouseExportRunner.Status.SEALED);
        verify(exports).export(3416, 4);
    }

    @Test void anAlreadySealedBatchClosesNothing() {
        when(batches.openOrGet(DAY)).thenReturn(new Batch(3416, DAY, State.SEALED, DAY.atTime(14, 5), DAY.atTime(14, 5, 52), 1));
        assertThat(runner.run(DAY).status()).isEqualTo(WarehouseExportRunner.Status.ALREADY_SEALED);
        verifyNoInteractions(decisions, closures, exports);
    }

    private static <T> T any() { return org.mockito.ArgumentMatchers.any(); }
}
