-- Feature150-A: the business calendar (docs/feature150/holiday-calendar.md ch.6.2).
--
-- Closed weekdays and dated holidays the store and the warehouse do not work on. This migration only records them;
-- Feature150-B moves the change deadline and Feature150-C stops the warehouse export on closed days. Until an
-- administrator registers something every day stays a business day, so nothing behaves differently.
--
-- Every change is one row appended to business_calendar_changes. Its trigger locks the single control row, checks the
-- administrator and the rules, then applies the change to business_closed_weekdays or business_holidays. Those two
-- tables refuse any write that is not applied by a change row of the same transaction.

CREATE TABLE business_calendar_control (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    version BIGINT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);
INSERT INTO business_calendar_control(id, version, updated_at) VALUES (1, 0, clock_timestamp());

-- ISO day of week: 1 = Monday ... 7 = Sunday.
CREATE TABLE business_closed_weekdays (
    iso_dow SMALLINT PRIMARY KEY CHECK (iso_dow BETWEEN 1 AND 7),
    recording_xid xid8 NOT NULL
);

CREATE TABLE business_holidays (
    holiday_date DATE PRIMARY KEY,
    name VARCHAR(100) NOT NULL CHECK (btrim(name) <> ''),
    recording_xid xid8 NOT NULL
);

CREATE TABLE business_calendar_changes (
    id BIGSERIAL PRIMARY KEY,
    change_type VARCHAR(20) NOT NULL
        CHECK (change_type IN ('ADD_HOLIDAY', 'REMOVE_HOLIDAY', 'CLOSE_WEEKDAY', 'OPEN_WEEKDAY')),
    holiday_date DATE,
    iso_dow SMALLINT CHECK (iso_dow BETWEEN 1 AND 7),
    -- The holiday's name; for REMOVE_HOLIDAY the trigger copies the removed holiday's name.
    name VARCHAR(100) CHECK (btrim(name) <> ''),
    admin_account_id BIGINT NOT NULL REFERENCES admin_accounts(id) ON DELETE RESTRICT,
    admin_username VARCHAR(100) NOT NULL CHECK (btrim(admin_username) <> ''),
    recording_xid xid8 NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CHECK ((change_type IN ('ADD_HOLIDAY', 'REMOVE_HOLIDAY')) = (holiday_date IS NOT NULL)),
    CHECK ((change_type IN ('CLOSE_WEEKDAY', 'OPEN_WEEKDAY')) = (iso_dow IS NOT NULL)),
    CHECK (change_type NOT IN ('ADD_HOLIDAY', 'REMOVE_HOLIDAY') OR name IS NOT NULL),
    CHECK (change_type IN ('ADD_HOLIDAY', 'REMOVE_HOLIDAY') OR name IS NULL)
);
CREATE INDEX ix_business_calendar_changes_xid ON business_calendar_changes(recording_xid);

-- Whether a date is closed (a closed weekday or a dated holiday).
CREATE FUNCTION f150_is_closed(target DATE) RETURNS BOOLEAN LANGUAGE SQL STABLE AS $$
 SELECT EXISTS(SELECT 1 FROM business_holidays WHERE holiday_date = target)
     OR EXISTS(SELECT 1 FROM business_closed_weekdays WHERE iso_dow = extract(isodow FROM target)::SMALLINT);
$$;

-- The longest run of consecutive closed days that starts on or after first_day and touches [first_day, last_day].
CREATE FUNCTION f150_longest_closure(first_day DATE, last_day DATE) RETURNS INTEGER LANGUAGE plpgsql STABLE AS $$
DECLARE d DATE; run INTEGER := 0; longest INTEGER := 0;
BEGIN
 d := first_day;
 WHILE d <= last_day OR run > 0 LOOP
  IF f150_is_closed(d) THEN
   run := run + 1;
   IF run > longest THEN longest := run; END IF;
   IF run > 31 THEN RETURN run; END IF;
  ELSE
   run := 0;
  END IF;
  d := d + 1;
 END LOOP;
 RETURN longest;
END;
$$;

CREATE FUNCTION f150_change_insert() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE allowed BOOLEAN; today DATE; holiday business_holidays%ROWTYPE;
BEGIN
 IF TG_OP <> 'INSERT' THEN
  RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='A business calendar change is append only';
 END IF;
 PERFORM 1 FROM business_calendar_control WHERE id = 1 FOR UPDATE;
 SELECT emergency_shipping_allowed INTO allowed FROM admin_accounts WHERE id = NEW.admin_account_id AND enabled;
 IF allowed IS NOT TRUE THEN
  RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='Only an administrator allowed to ship urgently can change the business calendar';
 END IF;
 today := timezone('Asia/Tokyo', clock_timestamp())::DATE;
 IF NEW.change_type IN ('ADD_HOLIDAY', 'REMOVE_HOLIDAY') THEN
  IF NEW.holiday_date <= today OR NEW.holiday_date > today + 730 THEN
   RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='A holiday can be changed only from tomorrow up to two years ahead';
  END IF;
  SELECT * INTO holiday FROM business_holidays WHERE holiday_date = NEW.holiday_date;
 END IF;
 IF NEW.change_type = 'ADD_HOLIDAY' THEN
  IF holiday.holiday_date IS NOT NULL THEN
   RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='The date is already a holiday';
  END IF;
  IF EXISTS(SELECT 1 FROM orders WHERE change_deadline_at >= NEW.holiday_date AND change_deadline_at < NEW.holiday_date + 1
            AND status NOT IN ('CANCELLED', 'SHIPPED')) THEN
   RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Orders already have their change deadline on this date';
  END IF;
 ELSIF NEW.change_type = 'REMOVE_HOLIDAY' THEN
  IF holiday.holiday_date IS NULL THEN
   RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='The date is not a holiday';
  END IF;
  NEW.name := holiday.name;
 ELSIF NEW.change_type = 'CLOSE_WEEKDAY' THEN
  IF EXISTS(SELECT 1 FROM business_closed_weekdays WHERE iso_dow = NEW.iso_dow) THEN
   RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='The weekday is already closed';
  END IF;
  IF (SELECT count(*) FROM business_closed_weekdays) >= 6 THEN
   RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='At least one weekday must stay open';
  END IF;
  -- Today counts too: closing today's weekday would stop today's export (Feature150-C).
  IF EXISTS(SELECT 1 FROM orders WHERE change_deadline_at >= today
            AND extract(isodow FROM change_deadline_at)::SMALLINT = NEW.iso_dow
            AND status NOT IN ('CANCELLED', 'SHIPPED')) THEN
   RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Orders already have their change deadline on this weekday';
  END IF;
 ELSIF NEW.change_type = 'OPEN_WEEKDAY' THEN
  IF NOT EXISTS(SELECT 1 FROM business_closed_weekdays WHERE iso_dow = NEW.iso_dow) THEN
   RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='The weekday is not closed';
  END IF;
 END IF;
 UPDATE business_calendar_control SET version = version + 1, updated_at = clock_timestamp() WHERE id = 1;
 NEW.recording_xid := pg_current_xact_id();
 NEW.created_at := clock_timestamp();
 RETURN NEW;
END;
$$;
CREATE TRIGGER f150_change_insert BEFORE INSERT OR UPDATE OR DELETE ON business_calendar_changes
    FOR EACH ROW EXECUTE FUNCTION f150_change_insert();

-- Applies a checked change, then refuses a calendar that would close more than 30 days in a row (the change deadline
-- of Feature150-B must always find a business day).
CREATE FUNCTION f150_change_apply() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE today DATE;
BEGIN
 today := timezone('Asia/Tokyo', clock_timestamp())::DATE;
 IF NEW.change_type = 'ADD_HOLIDAY' THEN
  INSERT INTO business_holidays(holiday_date, name, recording_xid) VALUES (NEW.holiday_date, NEW.name, NEW.recording_xid);
 ELSIF NEW.change_type = 'REMOVE_HOLIDAY' THEN
  DELETE FROM business_holidays WHERE holiday_date = NEW.holiday_date;
 ELSIF NEW.change_type = 'CLOSE_WEEKDAY' THEN
  INSERT INTO business_closed_weekdays(iso_dow, recording_xid) VALUES (NEW.iso_dow, NEW.recording_xid);
 ELSE
  DELETE FROM business_closed_weekdays WHERE iso_dow = NEW.iso_dow;
 END IF;
 IF NEW.change_type IN ('ADD_HOLIDAY', 'CLOSE_WEEKDAY') AND f150_longest_closure(today, today + 761) > 30 THEN
  RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='The business calendar cannot close more than 30 days in a row';
 END IF;
 RETURN NULL;
END;
$$;
CREATE TRIGGER f150_change_apply AFTER INSERT ON business_calendar_changes
    FOR EACH ROW EXECUTE FUNCTION f150_change_apply();

-- The calendar tables are written only by f150_change_apply, for a change row of the same transaction.
CREATE FUNCTION f150_calendar_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE applied BOOLEAN;
BEGIN
 IF TG_OP = 'UPDATE' THEN
  RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='The business calendar is changed only through business_calendar_changes';
 END IF;
 IF TG_TABLE_NAME = 'business_holidays' THEN
  IF TG_OP = 'INSERT' THEN
   SELECT EXISTS(SELECT 1 FROM business_calendar_changes c WHERE c.recording_xid = pg_current_xact_id()
     AND c.change_type = 'ADD_HOLIDAY' AND c.holiday_date = NEW.holiday_date AND c.name = NEW.name
     AND NEW.recording_xid = pg_current_xact_id()) INTO applied;
  ELSE
   SELECT EXISTS(SELECT 1 FROM business_calendar_changes c WHERE c.recording_xid = pg_current_xact_id()
     AND c.change_type = 'REMOVE_HOLIDAY' AND c.holiday_date = OLD.holiday_date) INTO applied;
  END IF;
 ELSE
  IF TG_OP = 'INSERT' THEN
   SELECT EXISTS(SELECT 1 FROM business_calendar_changes c WHERE c.recording_xid = pg_current_xact_id()
     AND c.change_type = 'CLOSE_WEEKDAY' AND c.iso_dow = NEW.iso_dow AND NEW.recording_xid = pg_current_xact_id()) INTO applied;
  ELSE
   SELECT EXISTS(SELECT 1 FROM business_calendar_changes c WHERE c.recording_xid = pg_current_xact_id()
     AND c.change_type = 'OPEN_WEEKDAY' AND c.iso_dow = OLD.iso_dow) INTO applied;
  END IF;
 END IF;
 IF applied IS NOT TRUE THEN
  RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='The business calendar is changed only through business_calendar_changes';
 END IF;
 IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
 RETURN NEW;
END;
$$;
CREATE TRIGGER f150_holidays_guard BEFORE INSERT OR UPDATE OR DELETE ON business_holidays
    FOR EACH ROW EXECUTE FUNCTION f150_calendar_guard();
CREATE TRIGGER f150_weekdays_guard BEFORE INSERT OR UPDATE OR DELETE ON business_closed_weekdays
    FOR EACH ROW EXECUTE FUNCTION f150_calendar_guard();

-- Statements that would bypass the row triggers above: TRUNCATE of any calendar table, and removing the control row.
CREATE FUNCTION f150_calendar_statement_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 RAISE EXCEPTION USING ERRCODE='55000', MESSAGE='The business calendar is changed only through business_calendar_changes';
END;
$$;
CREATE TRIGGER f150_control_statement_guard BEFORE DELETE OR TRUNCATE ON business_calendar_control
    FOR EACH STATEMENT EXECUTE FUNCTION f150_calendar_statement_guard();
CREATE TRIGGER f150_holidays_statement_guard BEFORE TRUNCATE ON business_holidays
    FOR EACH STATEMENT EXECUTE FUNCTION f150_calendar_statement_guard();
CREATE TRIGGER f150_weekdays_statement_guard BEFORE TRUNCATE ON business_closed_weekdays
    FOR EACH STATEMENT EXECUTE FUNCTION f150_calendar_statement_guard();
CREATE TRIGGER f150_changes_statement_guard BEFORE TRUNCATE ON business_calendar_changes
    FOR EACH STATEMENT EXECUTE FUNCTION f150_calendar_statement_guard();
