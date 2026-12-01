package com.example.ecsite.service.threedsflow;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Feature153-A: the records of cancelling the PAY.JP Payment Flow of a change withdrawn after a verified 3D Secure
 * failure (V119). Every write commits on its own before any HTTP call. Payments and transactions are never written.
 */
@Repository
public class ThreeDsFlowCancellationStore {

    public enum Status { OPEN, CANCELED, REJECTED }

    public enum SendStatus { PENDING, ACCEPTED, REJECTED, UNCONFIRMED, ERROR, EXPIRED }

    public record Cancellation(long id, UUID controlId, long orderId, long paymentId, String flowId, Status status,
            LocalDateTime createdAt, LocalDateTime completedAt) {}

    public record Send(long id, long cancellationId, String idempotencyKey, SendStatus status, String errorCode,
            LocalDateTime createdAt, LocalDateTime completedAt) {
        boolean inFlight() { return status == SendStatus.PENDING || status == SendStatus.UNCONFIRMED; }
    }

    /** A V80 business closure whose Flow has not been recorded as canceled or rejected yet. */
    public record Candidate(UUID controlId, long orderId, long paymentId, String flowId) {}

    private static final String COLUMNS = "id,closure_control_id,order_id,payment_id,provider_payment_flow_id,status,"
            + "created_at,completed_at";
    private static final RowMapper<Cancellation> CANCELLATION = (r, n) -> new Cancellation(r.getLong("id"),
            r.getObject("closure_control_id", UUID.class), r.getLong("order_id"), r.getLong("payment_id"),
            r.getString("provider_payment_flow_id"), Status.valueOf(r.getString("status")),
            r.getObject("created_at", LocalDateTime.class), r.getObject("completed_at", LocalDateTime.class));
    private static final String SEND_COLUMNS = "id,cancellation_id,idempotency_key,status,error_code,created_at,completed_at";
    private static final RowMapper<Send> SEND = (r, n) -> new Send(r.getLong("id"), r.getLong("cancellation_id"),
            r.getString("idempotency_key"), SendStatus.valueOf(r.getString("status")), r.getString("error_code"),
            r.getObject("created_at", LocalDateTime.class), r.getObject("completed_at", LocalDateTime.class));

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public ThreeDsFlowCancellationStore(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** Oldest first. A REJECTED cancellation is left to an administrator and is not a candidate. */
    public List<Candidate> candidates(int limit) {
        return jdbc.query("""
                select b.control_id, b.order_id, p.id, p.provider_payment_id
                from order_edit_failure_business_closures b
                join payments p on p.id = b.new_payment_id
                where f153_flow_cancellable(b.control_id, p.id, p.provider_payment_id)
                  and not exists (select 1 from three_ds_flow_cancellations c
                                  where c.closure_control_id = b.control_id and c.status in ('CANCELED','REJECTED'))
                order by b.recorded_at, b.control_id
                limit ?
                """, (r, n) -> new Candidate(r.getObject(1, UUID.class), r.getLong(2), r.getLong(3), r.getString(4)), limit);
    }

    /** The cancellation of the candidate, created on first use. Empty when V119 no longer accepts the candidate. */
    public Optional<Cancellation> ensure(Candidate candidate) {
        return tx.execute(s -> {
            jdbc.update("""
                    insert into three_ds_flow_cancellations(closure_control_id, order_id, payment_id, provider_payment_flow_id,
                      status, created_at)
                    select ?, ?, ?, ?, 'OPEN', localtimestamp
                    where f153_flow_cancellable(?, ?, ?)
                    on conflict (closure_control_id) do nothing
                    """, candidate.controlId(), candidate.orderId(), candidate.paymentId(), candidate.flowId(),
                    candidate.controlId(), candidate.paymentId(), candidate.flowId());
            return find(candidate.controlId());
        });
    }

    public Optional<Cancellation> find(UUID controlId) {
        return jdbc.query("select " + COLUMNS + " from three_ds_flow_cancellations where closure_control_id=?",
                CANCELLATION, controlId).stream().findFirst();
    }

    public List<Cancellation> forOrder(long orderId) {
        return jdbc.query("select " + COLUMNS + " from three_ds_flow_cancellations where order_id=? order by id",
                CANCELLATION, orderId);
    }

    /** Feature153-B: one row per change of the order withdrawn after a 3D Secure failure, with its cancellation if any. */
    public record OrderRow(UUID controlId, long paymentId, String flowId, LocalDateTime withdrawnAt,
            Cancellation cancellation, List<Send> sends) {}

    public List<OrderRow> forOrderView(long orderId) {
        return jdbc.query("""
                select b.control_id, b.new_payment_id, p.provider_payment_id, timezone('Asia/Tokyo', b.recorded_at) withdrawn_at
                from order_edit_failure_business_closures b join payments p on p.id = b.new_payment_id
                where b.order_id = ? order by b.recorded_at, b.control_id
                """, (r, n) -> {
            UUID control = r.getObject(1, UUID.class);
            Cancellation cancellation = find(control).orElse(null);
            return new OrderRow(control, r.getLong(2), r.getString(3), r.getObject(4, LocalDateTime.class), cancellation,
                    cancellation == null ? List.of() : sends(cancellation.id()));
        }, orderId);
    }

    public List<Send> sends(long cancellationId) {
        return jdbc.query("select " + SEND_COLUMNS + " from three_ds_flow_cancellation_sends where cancellation_id=? order by id",
                SEND, cancellationId);
    }

    public Optional<Send> latestSend(long cancellationId) {
        return jdbc.query("select " + SEND_COLUMNS + " from three_ds_flow_cancellation_sends where cancellation_id=? "
                + "order by id desc limit 1", SEND, cancellationId).stream().findFirst();
    }

    /** A new send with a new key; committed before it is sent. Empty when V119 refuses it. */
    public Optional<Send> newSend(Cancellation cancellation) {
        return tx.execute(s -> {
            if (!lockOpen(cancellation.id())) return Optional.<Send>empty();
            if (latestSend(cancellation.id()).filter(Send::inFlight).isPresent()) return Optional.<Send>empty();
            return jdbc.query("insert into three_ds_flow_cancellation_sends(cancellation_id, idempotency_key, status, created_at) "
                    + "values (?, ?, 'PENDING', localtimestamp) returning " + SEND_COLUMNS, SEND, cancellation.id(),
                    "f153-" + UUID.randomUUID()).stream().findFirst();
        });
    }

    /** Records the answer of a send. Returns false when the send was already settled. */
    public boolean finishSend(long sendId, SendStatus status, String errorCode) {
        Boolean updated = tx.execute(s -> {
            var current = jdbc.query("select " + SEND_COLUMNS + " from three_ds_flow_cancellation_sends where id=? for update",
                    SEND, sendId).stream().findFirst();
            if (current.isEmpty() || !current.get().inFlight()) return false;
            if (current.get().status() == status) return true;
            return jdbc.update("update three_ds_flow_cancellation_sends set status=?, error_code=? where id=?",
                    status.name(), errorCode, sendId) == 1;
        });
        return Boolean.TRUE.equals(updated);
    }

    /**
     * Records the Flow as canceled after it was read as canceled. A cancel still in flight is settled as ACCEPTED in
     * the same transaction: whatever it did, the Flow ended canceled.
     */
    public boolean markCanceled(long cancellationId) {
        Boolean updated = tx.execute(s -> {
            var current = lock(cancellationId);
            if (current.isEmpty() || current.get().status() == Status.CANCELED) return false;
            jdbc.update("update three_ds_flow_cancellation_sends set status='ACCEPTED' where cancellation_id=? "
                    + "and status in ('PENDING','UNCONFIRMED')", cancellationId);
            return jdbc.update("update three_ds_flow_cancellations set status='CANCELED' where id=?", cancellationId) == 1;
        });
        return Boolean.TRUE.equals(updated);
    }

    /** PAY.JP answered that the Flow cannot be canceled; automatic sends stop. */
    public boolean markRejected(long cancellationId) {
        Boolean updated = tx.execute(s -> {
            if (!lockOpen(cancellationId)) return false;
            var latest = latestSend(cancellationId);
            if (latest.isEmpty() || latest.get().status() != SendStatus.REJECTED) return false;
            return jdbc.update("update three_ds_flow_cancellations set status='REJECTED' where id=?", cancellationId) == 1;
        });
        return Boolean.TRUE.equals(updated);
    }

    public boolean sendOlderThan(long sendId, Duration age) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select created_at <= timezone('Asia/Tokyo', clock_timestamp()) - ?::interval "
                + "from three_ds_flow_cancellation_sends where id=?", Boolean.class, age.toMillis() + " milliseconds", sendId));
    }

    private boolean lockOpen(long cancellationId) {
        return lock(cancellationId).filter(c -> c.status() == Status.OPEN).isPresent();
    }

    private Optional<Cancellation> lock(long cancellationId) {
        return jdbc.query("select " + COLUMNS + " from three_ds_flow_cancellations where id=? for update", CANCELLATION,
                cancellationId).stream().findFirst();
    }
}
