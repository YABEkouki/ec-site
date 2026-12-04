package com.example.ecsite.service.orderchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.example.ecsite.service.orderchange.AdminOrderHoldViewService.Category;
import com.example.ecsite.service.orderchange.AdminOrderHoldViewService.Item;
import com.example.ecsite.service.orderchange.AdminOrderHoldViewService.Kind;
import com.example.ecsite.service.orderchange.AdminOrderHoldViewService.Summary;

class AdminOrderHoldViewServiceTest {

    private static Item admission(long order, Category category, String linked, long elapsed, boolean stale) {
        return new Item(order, "ORDERED", Kind.ADMISSION, UUID.randomUUID(), category, "QUEUED", null, null, null, null,
                "ACCEPTED", linked, "", elapsed, stale);
    }

    @Test
    void admissionBehindAManualReviewOperationNeedsAnAdministrator() {
        var blocked = admission(8, Category.EDIT_OPEN_OVERDUE, "MANUAL_REVIEW", 10, false);
        assertThat(blocked.manual()).isTrue();
        assertThat(blocked.note()).contains("MANUAL_REVIEW");

        var progressing = admission(9, Category.EDIT_RECOVERY_PENDING, "AUTHORIZING", 10, false);
        assertThat(progressing.manual()).isFalse();
        assertThat(progressing.note()).isNull();
    }

    @Test
    void abortedOperationWithOpenReviewAdmissionExplainsTheAutomaticClosure() {
        var item = admission(10, Category.EDIT_REVIEW_REQUIRED, "ABORTED", 10, false);
        assertThat(item.manual()).isTrue();
        assertThat(item.note()).contains("照合処理が受付を自動で終了します").contains("not-adopted closure deferred");
    }

    @Test
    void summaryCountsDistinctOrdersAndOrderingPutsManualThenStaleFirst() {
        var automatic = admission(1, Category.EDIT_RECOVERY_PENDING, "AUTHORIZING", 5, false);
        var stale = admission(2, Category.EDIT_RECOVERY_PENDING, "AUTHORIZING", 90, true);
        var manual = admission(3, Category.EDIT_OPEN_OVERDUE, "MANUAL_REVIEW", 1, false);
        var sameOrder = admission(3, Category.EDIT_RECOVERY_PENDING, "AUTHORIZING", 1, false);
        var items = List.of(automatic, stale, manual, sameOrder);
        assertThat(AdminOrderHoldViewService.summarize(items)).isEqualTo(new Summary(3, 1, 1));
        assertThat(items.stream().sorted(AdminOrderHoldViewService.ORDER).toList())
                .startsWith(manual, stale);
    }

    // Feature156: the after-window work shows its progress; a spent budget needs an administrator.
    @Test
    void afterWindowWorkShowsProgressAndASpentBudgetNeedsAnAdministrator() {
        var settling = new Item(11, "ORDERED", Kind.ADMISSION, UUID.randomUUID(), Category.EDIT_OPEN_OVERDUE, "HELD", null,
                null, null, null, "ACCEPTED", "ABORT_UNKNOWN", "", 10, false, "SETTLE", 3);
        assertThat(settling.manual()).isFalse();
        assertThat(settling.afterWindowProgress()).contains("不要な新与信の取消").contains("3/20回");

        var forward = new Item(12, "ORDERED", Kind.ADMISSION, UUID.randomUUID(), Category.EDIT_RECOVERY_PENDING, "RECOVERY_PENDING",
                null, null, null, null, "ACCEPTED", "COMMIT_PENDING", "", 10, false, "FORWARD", 19);
        assertThat(forward.afterWindowProgress()).contains("注文の切替の完了").contains("19/20回");

        var spent = new Item(13, "ORDERED", Kind.ADMISSION, UUID.randomUUID(), Category.EDIT_AFTER_WINDOW_EXHAUSTED, "HELD", null,
                null, null, null, "ACCEPTED", "COMMIT_PENDING", "", 10, false, "FORWARD", 20);
        assertThat(spent.manual()).isTrue();
        assertThat(spent.afterWindowProgress()).isNull();
        assertThat(spent.category().getGuidance()).contains("20回").contains("開発担当");

        assertThat(admission(14, Category.EDIT_RECOVERY_PENDING, "AUTHORIZING", 1, false).afterWindowProgress()).isNull();
    }
}
