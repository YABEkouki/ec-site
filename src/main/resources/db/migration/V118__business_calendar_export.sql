-- Feature150-C: the warehouse export does not run on a closed business date (V116 calendar).
--
-- A new REGULAR batch cannot be opened for a business date that is closed now (a closed weekday or a holiday).
-- No change deadline falls on a closed date after V117, and the export picks every unprepared order whose
-- deadline is on or before its business date, so orders held on the previous business day are judged again by
-- the next business day's batch. A batch already opened (for example a pass interrupted before sealing) is still
-- resumed and sealed even if its date became closed afterwards: only the insert of a new batch is refused.
-- Everything else in f131_batch_guard is unchanged from V86.

CREATE OR REPLACE FUNCTION f131_batch_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE db_now TIMESTAMP; lines INTEGER;
BEGIN
    IF TG_OP = 'TRUNCATE' OR TG_OP = 'DELETE' THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='Warehouse export batches cannot be removed';
    END IF;
    db_now = timezone('Asia/Tokyo', clock_timestamp());
    IF TG_OP = 'INSERT' THEN
        IF NEW.state <> 'OPEN' OR NEW.sealed_at IS NOT NULL OR NEW.line_count IS NOT NULL
            OR NEW.business_date IS NULL OR db_now < NEW.business_date + TIME '14:05' THEN
            RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='A warehouse export batch opens only after 14:05 of its business date';
        END IF;
        -- Feature150-C: no regular batch on a closed business date (lock order: batch, then the calendar row).
        PERFORM 1 FROM business_calendar_control WHERE id = 1 FOR SHARE;
        -- An existing batch of the date is left to the unique constraint (openOrGet inserts with ON CONFLICT DO NOTHING),
        -- so a batch opened before its date became closed is still returned and resumed.
        IF f150_is_closed(NEW.business_date) AND NOT EXISTS(SELECT 1 FROM warehouse_export_batches
                WHERE business_date = NEW.business_date AND kind = NEW.kind) THEN
            RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='No warehouse export batch opens on a closed business date';
        END IF;
        NEW.opened_at = db_now; NEW.open_xid = pg_current_xact_id(); NEW.recorded_at = clock_timestamp();
        RETURN NEW;
    END IF;
    IF OLD.state <> 'OPEN' OR NEW.state <> 'SEALED'
        OR ROW(NEW.id, NEW.business_date, NEW.kind, NEW.opened_at, NEW.open_xid, NEW.recorded_at)
           IS DISTINCT FROM ROW(OLD.id, OLD.business_date, OLD.kind, OLD.opened_at, OLD.open_xid, OLD.recorded_at) THEN
        RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='A warehouse export batch can only be sealed once';
    END IF;
    -- The row is locked here; line writers hold FOR SHARE on it until they commit, so the count is final.
    SELECT count(*) INTO lines FROM warehouse_export_lines WHERE batch_id = NEW.id;
    NEW.sealed_at = db_now; NEW.line_count = lines;
    RETURN NEW;
END;
$$;
