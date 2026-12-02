package com.example.ecsite.service.order.history;

import java.util.*;

/** Pure constrained ordering: newest content revision first. Feature154-C1: no legacy placement remains. */
public final class CustomerOrderChangeHistoryOrdering {
    public List<VerifiedOrderChange> order(List<VerifiedOrderChange> changes) {
        Objects.requireNonNull(changes);
        var ids = new HashSet<Long>(); var revisions = new HashSet<Integer>();
        var chain = new ArrayList<VerifiedOrderChange>(changes.size());
        for (var change : changes) {
            if (!ids.add(change.historyId())) throw new IllegalStateException("Duplicate verified change");
            if (change.after().contentRevision() != Math.incrementExact(change.before().contentRevision())
                    || !revisions.add(change.after().contentRevision()))
                throw new IllegalStateException("Invalid verified revision sequence");
            chain.add(change);
        }
        chain.sort(Comparator.comparingInt((VerifiedOrderChange c) -> c.after().contentRevision()).reversed());
        return List.copyOf(chain);
    }
}
