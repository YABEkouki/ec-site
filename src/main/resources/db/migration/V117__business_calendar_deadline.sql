-- Feature150-B: the change deadline follows the business calendar (V116).
--
-- Rule (Asia/Tokyo wall clock): an order formally accepted on a business day before 14:00 has its
-- deadline at 14:00 of that day; otherwise at 14:00 of the first business day after the acceptance day.
-- With no closed weekday and no holiday this is the V81 rule (same day before 14:00, else next day).
--   * f150_change_deadline computes it; V116 keeps every closure at 30 days or less, so 31 days suffice.
--   * the V81 CHECK ck_orders_acceptance_deadline is replaced by a trigger. On the first formal acceptance
--     it takes the calendar control row FOR SHARE (lock order: Order, then the calendar; a calendar change
--     locks only the calendar row and counts orders) and requires the deadline to equal the function.
--     Deadlines already fixed are never recalculated (V81 immutability is unchanged).
--   * same-day emergency shipping (V99) now requires a deadline on a later day than the acceptance
--     ("the next business day") instead of exactly the next day.

CREATE FUNCTION f150_change_deadline(accepted TIMESTAMP WITHOUT TIME ZONE) RETURNS TIMESTAMP WITHOUT TIME ZONE
LANGUAGE plpgsql STABLE AS $$
DECLARE
    accepted_day DATE;
    i INTEGER;
BEGIN
    IF accepted IS NULL THEN
        RETURN NULL;
    END IF;
    accepted_day := accepted::date;
    IF accepted < accepted_day + TIME '14:00' AND NOT f150_is_closed(accepted_day) THEN
        RETURN accepted_day + TIME '14:00';
    END IF;
    FOR i IN 1..31 LOOP
        IF NOT f150_is_closed(accepted_day + i) THEN
            RETURN (accepted_day + i) + TIME '14:00';
        END IF;
    END LOOP;
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='No business day within 31 days after the acceptance day';
END;
$$;

ALTER TABLE orders DROP CONSTRAINT ck_orders_acceptance_deadline;

CREATE FUNCTION f150_order_deadline_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.accepted_at IS NULL THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.accepted_at IS NOT NULL THEN
        -- Already accepted: V81 keeps the stamp and the deadline immutable.
        RETURN NEW;
    END IF;
    PERFORM 1 FROM business_calendar_control WHERE id = 1 FOR SHARE;
    IF NEW.change_deadline_at IS DISTINCT FROM f150_change_deadline(NEW.accepted_at) THEN
        RAISE EXCEPTION USING ERRCODE='23514',
            MESSAGE='The change deadline must be 14:00 of the acceptance business day or of the next business day';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER orders_f150_deadline_guard BEFORE INSERT OR UPDATE ON orders
    FOR EACH ROW EXECUTE FUNCTION f150_order_deadline_guard();

-- V99 with the same-day condition read as "the deadline is on a later business day".
CREATE OR REPLACE FUNCTION f136_emergency_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    o orders%ROWTYPE;
    a admin_accounts%ROWTYPE;
    db_now TIMESTAMP WITHOUT TIME ZONE;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='Emergency shipping records are append-only';
    END IF;
    db_now := timezone('Asia/Tokyo', clock_timestamp());
    -- Lock order: Order, then Payments (read only here), then the administrator.
    SELECT * INTO o FROM orders WHERE id = NEW.order_id FOR UPDATE;
    IF o.id IS NULL THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Emergency shipping requires an existing order';
    END IF;
    SELECT * INTO a FROM admin_accounts WHERE id = NEW.admin_account_id FOR SHARE;
    IF a.id IS NULL OR NOT a.enabled OR NOT a.emergency_shipping_allowed
        OR a.username IS DISTINCT FROM NEW.admin_username THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='The administrator is not allowed to start emergency shipping';
    END IF;
    IF o.shipping_preparation_started_at IS NOT NULL OR o.shipping_preparation_started_by_account_id IS NOT NULL
        OR o.shipping_preparation_started_by_username IS NOT NULL THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='Shipping preparation has already started';
    END IF;
    IF o.status NOT IN ('ORDERED', 'PAID') OR o.change_deadline_at IS NULL THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='The order cannot be shipped in an emergency in this state';
    END IF;
    IF NEW.mode IS NULL OR NEW.mode NOT IN ('AFTER_DEADLINE', 'SAME_DAY') THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Unknown emergency shipping mode';
    END IF;
    IF NEW.mode = 'SAME_DAY' AND (o.acceptance_mode IS DISTINCT FROM 'AUTHORIZED_ACCEPTANCE' OR o.accepted_at IS NULL
            OR o.change_deadline_at::date <= o.accepted_at::date
            OR NEW.prepared_at IS NULL OR NEW.prepared_at::date IS DISTINCT FROM o.accepted_at::date
            OR NEW.prepared_at < o.accepted_at OR NEW.prepared_at >= o.change_deadline_at) THEN
        RAISE EXCEPTION USING ERRCODE='23514',
            MESSAGE='Same-day emergency shipping requires an order whose deadline is a later business day, prepared on its acceptance day';
    END IF;
    IF EXISTS(SELECT 1 FROM order_change_operations WHERE order_id = o.id AND state NOT IN ('COMPLETED', 'ABORTED'))
        OR f131_order_has_blocking_admission(o.id)
        OR EXISTS(SELECT 1 FROM payment_transactions t JOIN payments x ON x.id = t.payment_id
                  WHERE x.order_id = o.id AND t.status = 'PENDING') THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Unresolved order change or payment work blocks emergency shipping';
    END IF;
    IF EXISTS(SELECT 1 FROM payment_discrepancies d JOIN payments x ON x.id = d.payment_id
              WHERE x.order_id = o.id AND d.status = 'OPEN') THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='An open payment discrepancy blocks emergency shipping';
    END IF;
    NEW.order_status := o.status;
    NEW.content_revision := o.content_revision;
    NEW.total_amount := o.total_amount;
    NEW.active_payment_id := o.active_payment_id;
    NEW.change_deadline_at := o.change_deadline_at;
    NEW.accepted_at := o.accepted_at;
    NEW.observed_before_deadline := db_now < o.change_deadline_at;
    NEW.created_at := db_now;
    RETURN NEW;
END;
$$;

