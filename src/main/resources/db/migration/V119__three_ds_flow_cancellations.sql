-- Feature153-A: cancelling the PAY.JP Payment Flow of a change the customer withdrew after a verified 3D Secure
-- failure (docs/feature153/three-ds-flow-cancel.md).
--
-- V80 closes such a change locally and never cancels its Flow, so the Flow stays requires_payment_method and the
-- discrepancy audit reports it forever. A record here may exist only for a V80 business closure: the new payment is
-- FAILED by THREE_DS_FAILED, its change is ABORTED, and the Flow is the one that failed. Payments and transactions
-- are never changed by this feature.
--   Cancellations: OPEN -> CANCELED / REJECTED, REJECTED -> CANCELED
--   Sends:         PENDING -> ACCEPTED / REJECTED / UNCONFIRMED / ERROR / EXPIRED, UNCONFIRMED -> the same final ones
-- CANCELED is recorded only after the Flow was read as canceled. No card data, client secret or response body is kept.
-- Times are Asia/Tokyo wall-clock values read from the database clock. No function sets timezone.

CREATE TABLE three_ds_flow_cancellations (
    id BIGSERIAL PRIMARY KEY,
    closure_control_id UUID NOT NULL UNIQUE REFERENCES order_edit_failure_business_closures(control_id) ON DELETE RESTRICT,
    order_id BIGINT NOT NULL REFERENCES orders(id) ON DELETE RESTRICT,
    payment_id BIGINT NOT NULL UNIQUE REFERENCES payments(id) ON DELETE RESTRICT,
    provider_payment_flow_id VARCHAR(255) NOT NULL CHECK (provider_payment_flow_id ~ '^pfw_[A-Za-z0-9_-]{1,251}$'),
    status VARCHAR(20) NOT NULL CHECK (status IN ('OPEN','CANCELED','REJECTED')),
    created_at TIMESTAMP NOT NULL,
    completed_at TIMESTAMP,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK ((status IS NOT DISTINCT FROM 'OPEN') IS NOT DISTINCT FROM (completed_at IS NULL))
);
CREATE INDEX idx_three_ds_flow_cancellations_order ON three_ds_flow_cancellations(order_id, id);

CREATE TABLE three_ds_flow_cancellation_sends (
    id BIGSERIAL PRIMARY KEY,
    cancellation_id BIGINT NOT NULL REFERENCES three_ds_flow_cancellations(id) ON DELETE RESTRICT,
    idempotency_key VARCHAR(100) NOT NULL CHECK (idempotency_key ~ '^[A-Za-z0-9_-]{1,100}$'),
    status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING','ACCEPTED','REJECTED','UNCONFIRMED','ERROR','EXPIRED')),
    error_code VARCHAR(100) CHECK (error_code ~ '^[A-Za-z0-9_]{1,100}$'),
    created_at TIMESTAMP NOT NULL,
    completed_at TIMESTAMP,
    CONSTRAINT uq_three_ds_flow_cancellation_send_key UNIQUE (idempotency_key),
    CHECK ((status IN ('PENDING','UNCONFIRMED')) IS NOT DISTINCT FROM (completed_at IS NULL))
);
CREATE UNIQUE INDEX uq_three_ds_flow_cancellation_send_in_flight ON three_ds_flow_cancellation_sends(cancellation_id)
    WHERE status IN ('PENDING','UNCONFIRMED');

-- The single eligibility rule, shared by the application and the guard below.
CREATE FUNCTION f153_flow_cancellable(control UUID, payment BIGINT, flow TEXT) RETURNS BOOLEAN LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT 1 FROM order_edit_failure_business_closures b
        JOIN payments p ON p.id = b.new_payment_id AND p.order_id = b.order_id
        JOIN order_change_operations c ON c.new_payment_id = p.id AND c.order_id = b.order_id
        WHERE b.control_id = control AND p.id = payment AND p.provider_payment_id = flow
          AND p.provider = 'PAYJP' AND p.payment_method = 'CARD' AND p.status = 'FAILED'
          AND c.state = 'ABORTED' AND c.execution_version IS NOT NULL
          AND EXISTS (SELECT 1 FROM payment_transactions t WHERE t.payment_id = p.id
                        AND t.transaction_type = 'AUTHORIZE' AND t.purpose = 'ORDER_CHANGE_AUTHORIZATION'
                        AND t.status = 'FAILED' AND t.failure_code = 'THREE_DS_FAILED'
                        AND t.provider_transaction_id = flow)
          AND NOT EXISTS (SELECT 1 FROM orders o WHERE o.id = b.order_id AND o.active_payment_id = p.id))
$$;

CREATE FUNCTION f153_cancellation_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    latest three_ds_flow_cancellation_sends%ROWTYPE;
BEGIN
    IF TG_OP = 'DELETE' OR TG_OP = 'TRUNCATE' THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='3D Secure Flow cancellations cannot be removed';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NOT f153_flow_cancellable(NEW.closure_control_id, NEW.payment_id, NEW.provider_payment_flow_id)
           OR NOT EXISTS (SELECT 1 FROM order_edit_failure_business_closures b
                          WHERE b.control_id = NEW.closure_control_id AND b.order_id = NEW.order_id) THEN
            RAISE EXCEPTION USING ERRCODE='23514',
                MESSAGE='A 3D Secure Flow cancellation needs a change withdrawn after a verified 3D Secure failure';
        END IF;
        NEW.status := 'OPEN';
        NEW.completed_at := NULL;
        NEW.created_at := timezone('Asia/Tokyo', clock_timestamp());
        NEW.recorded_at := clock_timestamp();
        RETURN NEW;
    END IF;
    IF ROW(NEW.id, NEW.closure_control_id, NEW.order_id, NEW.payment_id, NEW.provider_payment_flow_id, NEW.created_at,
           NEW.recorded_at)
       IS DISTINCT FROM ROW(OLD.id, OLD.closure_control_id, OLD.order_id, OLD.payment_id, OLD.provider_payment_flow_id,
           OLD.created_at, OLD.recorded_at) THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='A 3D Secure Flow cancellation cannot be redefined';
    END IF;
    IF NOT ((OLD.status = 'OPEN' AND NEW.status IN ('CANCELED','REJECTED'))
            OR (OLD.status = 'REJECTED' AND NEW.status = 'CANCELED')) THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='A 3D Secure Flow cancellation status transition is not allowed';
    END IF;
    IF EXISTS (SELECT 1 FROM three_ds_flow_cancellation_sends s WHERE s.cancellation_id = NEW.id AND s.status = 'PENDING') THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='A 3D Secure Flow cancellation cannot end while a cancel is being sent';
    END IF;
    IF NEW.status = 'REJECTED' THEN
        SELECT * INTO latest FROM three_ds_flow_cancellation_sends WHERE cancellation_id = NEW.id ORDER BY id DESC LIMIT 1;
        IF latest.id IS NULL OR latest.status IS DISTINCT FROM 'REJECTED' THEN
            RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='A 3D Secure Flow cancellation is rejected only by a rejected cancel';
        END IF;
    END IF;
    IF NEW.status = 'CANCELED' AND EXISTS (SELECT 1 FROM three_ds_flow_cancellation_sends s
                                           WHERE s.cancellation_id = NEW.id AND s.status = 'UNCONFIRMED') THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='Settle the unconfirmed cancel before recording the Flow as canceled';
    END IF;
    NEW.completed_at := timezone('Asia/Tokyo', clock_timestamp());
    RETURN NEW;
END
$$;

CREATE TRIGGER three_ds_flow_cancellation_guard BEFORE INSERT OR UPDATE OR DELETE ON three_ds_flow_cancellations
    FOR EACH ROW EXECUTE FUNCTION f153_cancellation_guard();
CREATE TRIGGER three_ds_flow_cancellation_truncate BEFORE TRUNCATE ON three_ds_flow_cancellations
    FOR EACH STATEMENT EXECUTE FUNCTION f153_cancellation_guard();

CREATE FUNCTION f153_send_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    parent three_ds_flow_cancellations%ROWTYPE;
BEGIN
    IF TG_OP = 'DELETE' OR TG_OP = 'TRUNCATE' THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='3D Secure Flow cancel sends cannot be removed';
    END IF;
    IF TG_OP = 'INSERT' THEN
        SELECT * INTO parent FROM three_ds_flow_cancellations WHERE id = NEW.cancellation_id FOR UPDATE;
        IF parent.id IS NULL OR parent.status <> 'OPEN'
           OR NOT f153_flow_cancellable(parent.closure_control_id, parent.payment_id, parent.provider_payment_flow_id) THEN
            RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='A cancel is sent only for an open 3D Secure Flow cancellation';
        END IF;
        NEW.status := 'PENDING';
        NEW.error_code := NULL;
        NEW.completed_at := NULL;
        NEW.created_at := timezone('Asia/Tokyo', clock_timestamp());
        RETURN NEW;
    END IF;
    IF ROW(NEW.id, NEW.cancellation_id, NEW.idempotency_key, NEW.created_at)
       IS DISTINCT FROM ROW(OLD.id, OLD.cancellation_id, OLD.idempotency_key, OLD.created_at) THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='A 3D Secure Flow cancel send cannot be redefined';
    END IF;
    IF NOT (OLD.status IN ('PENDING','UNCONFIRMED')
            AND NEW.status IN ('ACCEPTED','REJECTED','UNCONFIRMED','ERROR','EXPIRED')) THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='A 3D Secure Flow cancel send status transition is not allowed';
    END IF;
    NEW.completed_at := CASE WHEN NEW.status = 'UNCONFIRMED' THEN NULL ELSE timezone('Asia/Tokyo', clock_timestamp()) END;
    RETURN NEW;
END
$$;

CREATE TRIGGER three_ds_flow_cancellation_send_guard BEFORE INSERT OR UPDATE OR DELETE ON three_ds_flow_cancellation_sends
    FOR EACH ROW EXECUTE FUNCTION f153_send_guard();
CREATE TRIGGER three_ds_flow_cancellation_send_truncate BEFORE TRUNCATE ON three_ds_flow_cancellation_sends
    FOR EACH STATEMENT EXECUTE FUNCTION f153_send_guard();
