package com.example.ecsite.service.order.history;

import java.time.Instant;
import java.util.Objects;
import com.example.ecsite.service.order.evidence.OrderContentSnapshot;

/** Internal verified content; a display mapper must explicitly select fields.
 * Feature154-C1: only Feature125 changes are verified; the legacy delta shape is gone. */
public record VerifiedOrderChange(long historyId,String route,Instant changedAt,
        OrderContentSnapshot before,OrderContentSnapshot after) {
    public VerifiedOrderChange {
        Objects.requireNonNull(route);Objects.requireNonNull(changedAt);Objects.requireNonNull(before);Objects.requireNonNull(after);
    }
    public Instant sortInstant(){return changedAt;}
    @Override public String toString(){return "VerifiedOrderChange[redacted]";}
}
