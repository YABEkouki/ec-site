-- Feature179: an unpaid order whose Payment Flow id was never recorded (docs/feature179/missing-provider-id.md).
--
-- When the POST that creates the Payment Flow fails, or its answer cannot be saved, the initial authorization is left
-- PENDING without provider_payment_id. No card can ever be authorized for it: the client secret comes only with that
-- POST's answer, which the application did not keep, and the same POST is never sent again. Such an order is closed
-- like any unpaid order, but nothing is sent to PAY.JP: the closure keeps provider_payment_flow_id NULL, never becomes
-- SENDING and has no sends. It goes REQUESTED -> CLOSED (in the transaction that fails the payment and cancels the
-- order; the V110 commit checks apply unchanged) or REQUESTED -> RELEASED.
-- While such a closure is open no payment id can be recorded for the order. After it is closed the authorization is
-- FAILED and a late answer is refused by the application.

ALTER TABLE unpaid_order_closures ALTER COLUMN provider_payment_flow_id DROP NOT NULL;

-- V110's rule, plus: the payment may have no provider id at all (NULL; any other value must still be a pfw_ id).
CREATE OR REPLACE FUNCTION f142_unpaid_order_closable(target BIGINT) RETURNS BOOLEAN LANGUAGE sql VOLATILE AS $$
    SELECT EXISTS (
        SELECT 1 FROM orders o
        JOIN payments p ON p.id = o.active_payment_id AND p.order_id = o.id
        JOIN payment_transactions t ON t.payment_id = p.id
        WHERE o.id = target AND o.status = 'ORDERED' AND o.acceptance_mode = 'AUTHORIZED_ACCEPTANCE'
          AND o.accepted_at IS NULL AND o.shipping_preparation_started_at IS NULL
          AND o.ordered_at <= timezone('Asia/Tokyo', clock_timestamp()) - INTERVAL '60 minutes'
          AND p.provider = 'PAYJP' AND p.payment_method = 'CARD' AND p.status IN ('PENDING','REQUIRES_ACTION')
          AND (p.provider_payment_id ~ '^pfw_[A-Za-z0-9_-]{1,251}$'
               OR (p.provider_payment_id IS NULL AND p.status = 'PENDING'))
          AND p.amount = o.total_amount
          AND t.transaction_type = 'AUTHORIZE' AND t.status = 'PENDING' AND t.purpose = 'INITIAL_ORDER_AUTHORIZATION'
          AND t.order_change_operation_id IS NULL AND t.amount = p.amount
          AND t.order_content_revision = o.content_revision
          AND (SELECT count(*) FROM payment_transactions x WHERE x.payment_id = p.id) = 1
          AND NOT EXISTS (SELECT 1 FROM payments x WHERE x.order_id = o.id AND x.id <> p.id
                          AND x.status NOT IN ('FAILED','CANCELLED'))
          AND NOT EXISTS (SELECT 1 FROM payments x JOIN payment_transactions y ON y.payment_id = x.id
                          WHERE x.order_id = o.id AND y.id <> t.id AND y.status = 'PENDING')
          AND NOT EXISTS (SELECT 1 FROM order_change_operations c WHERE c.order_id = o.id)
          AND NOT EXISTS (SELECT 1 FROM checkout_card_sends s WHERE s.order_id = o.id
                          AND s.status IN ('PENDING','UNCONFIRMED')))
$$;

-- V110's guard; the recorded flow id may be NULL (matching a payment without one), and such a closure is never sent.
CREATE OR REPLACE FUNCTION f142_closure_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    db_now TIMESTAMP;
    latest unpaid_order_closure_sends%ROWTYPE;
BEGIN
    IF TG_OP = 'DELETE' OR TG_OP = 'TRUNCATE' THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='Unpaid order closures cannot be removed';
    END IF;
    db_now := timezone('Asia/Tokyo', clock_timestamp());
    IF TG_OP = 'UPDATE' AND NEW.status = 'SENDING' AND NEW.provider_payment_flow_id IS NULL THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='A closure without a Payment Flow is never sent';
    END IF;
    -- A closure that may still be sent is decided under the order and payment locks.
    IF TG_OP = 'INSERT' OR NEW.status = 'SENDING' THEN
        PERFORM 1 FROM orders WHERE id = NEW.order_id FOR UPDATE;
        PERFORM 1 FROM payments WHERE order_id = NEW.order_id ORDER BY id FOR UPDATE;
        IF NOT f142_unpaid_order_closable(NEW.order_id) OR NOT EXISTS (
                SELECT 1 FROM orders o JOIN payments p ON p.id = o.active_payment_id
                JOIN payment_transactions t ON t.payment_id = p.id
                WHERE o.id = NEW.order_id AND p.id = NEW.payment_id AND t.id = NEW.transaction_id
                  AND p.provider_payment_id IS NOT DISTINCT FROM NEW.provider_payment_flow_id) THEN
            RAISE EXCEPTION USING ERRCODE='23514',
                MESSAGE='An unpaid order closure needs an unaccepted order whose initial card authorization is pending';
        END IF;
    END IF;
    IF TG_OP = 'INSERT' THEN
        NEW.status := 'REQUESTED';
        NEW.release_reason := NULL;
        NEW.completed_at := NULL;
        NEW.created_at := db_now;
        NEW.recorded_at := clock_timestamp();
        RETURN NEW;
    END IF;
    IF ROW(NEW.id, NEW.order_id, NEW.payment_id, NEW.transaction_id, NEW.provider_payment_flow_id, NEW.requested_by_type,
           NEW.requested_by_account_id, NEW.requested_by_username, NEW.internal_note, NEW.created_at, NEW.recorded_at)
       IS DISTINCT FROM ROW(OLD.id, OLD.order_id, OLD.payment_id, OLD.transaction_id, OLD.provider_payment_flow_id,
           OLD.requested_by_type, OLD.requested_by_account_id, OLD.requested_by_username, OLD.internal_note,
           OLD.created_at, OLD.recorded_at) THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='An unpaid order closure cannot be redefined';
    END IF;
    IF NOT ((OLD.status = 'REQUESTED' AND NEW.status IN ('SENDING','CLOSED','RELEASED'))
            OR (OLD.status = 'SENDING' AND NEW.status IN ('CLOSED','REJECTED'))) THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='An unpaid order closure status transition is not allowed';
    END IF;
    IF NEW.status = 'REJECTED' THEN
        SELECT * INTO latest FROM unpaid_order_closure_sends WHERE closure_id = NEW.id ORDER BY id DESC LIMIT 1;
        IF latest.id IS NULL OR latest.status IS DISTINCT FROM 'REJECTED' THEN
            RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='A closure is rejected only by a rejected cancel';
        END IF;
    END IF;
    IF NEW.status = 'SENDING' THEN
        NEW.completed_at := NULL;
    ELSE
        NEW.completed_at := db_now;
    END IF;
    RETURN NEW;
END;
$$;

-- No payment id is recorded for an order while a closure without a Payment Flow is open.
CREATE FUNCTION f179_flowless_closure_fence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM unpaid_order_closures WHERE order_id = NEW.order_id
               AND status = 'REQUESTED' AND provider_payment_flow_id IS NULL) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='The order is being closed without a Payment Flow';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER f179_flowless_closure_fence BEFORE UPDATE OF provider_payment_id ON payments
    FOR EACH ROW WHEN (NEW.provider_payment_id IS DISTINCT FROM OLD.provider_payment_id)
    EXECUTE FUNCTION f179_flowless_closure_fence();
