-- Feature156-A: an owned (bulk order-edit, REAUTHORIZE) change may still settle or move forward after its
-- automatic window (docs/feature156/after-window-continuation.md).
--
-- V72 refuses every claim and every REQUEUE once automatic_until (acceptance + 10 minutes) has passed. Two kinds
-- of work then had no exit:
--   SETTLE  : the change was never switched and its new authorization succeeded (AUTHORIZED) or is being cancelled
--             (ABORTING, ABORT_UNKNOWN). The application already cancels such an authorization after the window
--             (decideForOrderEdit -> prepareAbort), but only from a claimed attempt.
--   FORWARD : the switch was decided (old authorization cancel decided before the 14:04 cutoff) and the change is
--             OLD_CANCEL_PENDING, OLD_CANCEL_UNKNOWN or COMMIT_PENDING. It can only move forward.
-- After the window only these may be claimed or requeued, with their own budget: at most 20 claims, the next one
-- at least 10 minutes after the previous one. Nothing new starts after the window: no reauthorization, no switch
-- decision (V83 cutoff), no other state. Every other V72 check is unchanged.
--
-- A change settled before the 14:05 final decision is ABORTED at 14:05, which V83 refused to decide, so the
-- Feature130-B closure (which needs a NOT_ADOPTED decision) could never close its admission. The final decision now
-- also accepts exactly that state: owned, never switched, ABORTED, admission parked REVIEW_REQUIRED /
-- REAUTHORIZATION_ABORTED; recorded as NOT_ADOPTED / HOLD / UNWOUND_BEFORE_DECISION.
--
-- A settle attempt whose cancel result was lost leaves the admission RECOVERY_PENDING; once the cancel is observed
-- (operation ABORTED, stock returned: the V113 release guard now also accepts ABORT_UNKNOWN) f156_reauth_park_aborted
-- records the REVIEW result the closure expects.
-- Lock order: runtime, order, operations, payments, ... (f125_reauth_lock / f125_execution_lock). No function sets
-- timezone.

-- The single rule, shared by the guards below and the application's candidate scan. NULL: nothing may continue.
CREATE FUNCTION f156_after_window_work(target UUID) RETURNS TEXT LANGUAGE SQL STABLE AS $$
 SELECT CASE
  WHEN op.switch_decided_at IS NOT NULL AND op.state IN ('OLD_CANCEL_PENDING','OLD_CANCEL_UNKNOWN','COMMIT_PENDING') THEN 'FORWARD'
  WHEN op.switch_decided_at IS NULL AND op.state IN ('AUTHORIZED','ABORTING','ABORT_UNKNOWN') THEN 'SETTLE'
 END
 FROM order_edit_admissions r
 JOIN order_change_operations op ON op.order_id=r.order_id AND op.submission_key=r.submission_key
 WHERE r.id=target AND r.route='REAUTHORIZE' AND r.admission_state='ACCEPTED' AND r.closed_at IS NULL
 AND r.applied_operation_id IS NULL AND f125_reauth_is_owned(r.order_id,op.id)
 AND op.application_xid IS NULL AND op.content_change_history_id IS NULL
 AND NOT EXISTS(SELECT 1 FROM order_change_flow_closures x WHERE x.operation_id=op.id AND x.status IN ('REQUESTED','SENDING'))
 AND NOT EXISTS(SELECT 1 FROM order_change_expired_closures x WHERE x.operation_id=op.id)
$$;
CREATE FUNCTION f156_after_window_claims(target UUID) RETURNS INTEGER LANGUAGE SQL STABLE AS $$
 SELECT count(*)::integer FROM order_edit_execution_attempts a JOIN order_edit_execution_controls c ON c.admission_id=a.admission_id
 WHERE a.admission_id=target AND a.claimed_at>=c.automatic_until
$$;
-- May one more attempt be claimed after the window now? (budget and spacing; the window itself is the caller's)
CREATE FUNCTION f156_after_window_claimable(target UUID) RETURNS BOOLEAN LANGUAGE SQL STABLE AS $$
 SELECT f156_after_window_work(target) IS NOT NULL AND f156_after_window_claims(target)<20
 AND NOT EXISTS(SELECT 1 FROM order_edit_execution_attempts a JOIN order_edit_execution_controls c ON c.admission_id=a.admission_id
  WHERE a.admission_id=target AND a.claimed_at>=c.automatic_until AND a.claimed_at>clock_timestamp()-interval '10 minutes')
$$;

-- In-window claims stay within max_get_attempts; after-window claims add at most 20 (f156_after_window_claimable).
-- get_attempt_count keeps counting every claim (V74/V75/V80/V85/V111/V113 compare it with the attempt rows).
ALTER TABLE order_edit_execution_controls DROP CONSTRAINT order_edit_execution_controls_check1;
ALTER TABLE order_edit_execution_controls ADD CONSTRAINT ck_execution_attempt_budget
 CHECK (get_attempt_count>=0 AND get_attempt_count<=max_get_attempts+20);

-- V72 with only the budget/window line changed.
CREATE OR REPLACE FUNCTION f125_execution_attempt_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE c order_edit_execution_controls%ROWTYPE; r order_edit_admissions%ROWTYPE;
BEGIN
    PERFORM f125_execution_check_runtime(NEW.admission_id);
    SELECT * INTO STRICT c FROM order_edit_execution_controls WHERE admission_id=NEW.admission_id;
    SELECT * INTO STRICT r FROM order_edit_admissions WHERE id=NEW.admission_id;
    PERFORM f125_execution_assert_unapplied(NEW.admission_id);
    IF r.execution_state<>'QUEUED' OR c.active_attempt_id IS NOT NULL
        OR (clock_timestamp()<c.automatic_until AND c.get_attempt_count>=c.max_get_attempts)
        OR (clock_timestamp()>=c.automatic_until AND NOT f156_after_window_claimable(NEW.admission_id))
        OR clock_timestamp()<c.next_attempt_at
        OR NEW.order_id<>c.order_id OR NEW.db_generation_id<>c.db_generation_id OR NEW.fencing_token<>c.fencing_token+1
        OR NEW.control_version<>c.version+1 OR NEW.recording_xid<>pg_current_xact_id()
        OR EXISTS(SELECT 1 FROM order_edit_execution_attempts a WHERE a.admission_id=c.admission_id AND NOT EXISTS(SELECT 1 FROM order_edit_execution_attempt_results x WHERE x.attempt_id=a.id AND x.disposition NOT IN ('REVIEW','UNKNOWN'))) THEN
        RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Claim state, ownership, deadline or token conflict';
    END IF;
    NEW.claimed_at=clock_timestamp();NEW.lease_until=NEW.claimed_at+c.lease_duration;NEW.baseline_digest=c.baseline_digest;
    RETURN NEW;
END;
$$;

-- V72 with only the REQUEUE budget changed. After the window a REQUEUE is accepted only for continuable work that
-- still has after-window claims left (spacing is enforced when the next claim is made).
CREATE OR REPLACE FUNCTION f125_execution_resolve(target UUID, attempt UUID, token BIGINT, expected_version BIGINT,
    disposition TEXT, reason TEXT, recovering BOOLEAN DEFAULT false, result_id UUID DEFAULT gen_random_uuid()) RETURNS VOID LANGUAGE plpgsql AS $$
DECLARE c order_edit_execution_controls%ROWTYPE; prior order_edit_execution_attempt_results%ROWTYPE;
BEGIN
    PERFORM f125_execution_lock(target);
    SELECT * INTO STRICT c FROM order_edit_execution_controls WHERE admission_id=target;
    IF result_id IS NULL OR expected_version IS NULL OR expected_version<0 OR token IS NULL THEN RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Invalid result identity'; END IF;
    SELECT * INTO prior FROM order_edit_execution_attempt_results WHERE id=result_id;
    IF FOUND THEN
        IF ROW(prior.admission_id,prior.attempt_id,prior.fencing_token,prior.control_version,prior.disposition,prior.reason_code,prior.recovery)
          IS DISTINCT FROM ROW(target,attempt,token,expected_version,disposition,reason,recovering) THEN
            RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Result identity reused with different request'; END IF;
        PERFORM f125_financial_assert_saved(target);
        RETURN;
    END IF;
    IF c.version<>expected_version THEN RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Execution result CAS conflict'; END IF;
    IF disposition='REQUEUE' AND (
        (clock_timestamp()<c.automatic_until AND c.get_attempt_count>=c.max_get_attempts)
        OR (clock_timestamp()>=c.automatic_until AND (f156_after_window_work(target) IS NULL OR f156_after_window_claims(target)>=20))) THEN
        RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Retry budget exhausted';
    END IF;
    INSERT INTO order_edit_execution_attempt_results(id,attempt_id,admission_id,order_id,fencing_token,control_version,recovery,disposition,reason_code)
        VALUES(result_id,attempt,target,c.order_id,token,c.version,recovering,disposition,reason);
    UPDATE order_edit_execution_controls SET fencing_token=fencing_token+1,active_attempt_id=null,lease_until=null,
        next_attempt_at=clock_timestamp()+retry_delay,version=version+1,updated_at=clock_timestamp() WHERE admission_id=target;
    IF disposition='UNKNOWN' THEN
        UPDATE order_edit_admissions SET execution_state='RECOVERY_PENDING',reason_code=reason,version=version+1 WHERE id=target;
    ELSIF disposition='REVIEW' THEN
        UPDATE order_edit_admissions SET execution_state='REVIEW_REQUIRED',reason_code=reason,version=version+1 WHERE id=target;
    ELSIF disposition='REQUEUE' THEN
        UPDATE order_edit_admissions SET execution_state='QUEUED',reason_code=reason,version=version+1 WHERE id=target;
    ELSE
        PERFORM f125_execution_close(target,CASE WHEN disposition='FAIL' THEN 'FAILED_UNAPPLIED' ELSE 'CLOSED_UNAPPLIED' END,reason);
    END IF;
END;
$$;

-- A settle attempt held UNKNOWN (cancel result lost) whose cancel has since been observed: record the REVIEW
-- result that a completed settle attempt records (REAUTHORIZATION_ABORTED), so the Feature130-B closure applies.
CREATE FUNCTION f156_reauth_park_aborted(target UUID, expected_version BIGINT) RETURNS VOID LANGUAGE plpgsql AS $$
DECLARE r order_edit_admissions%ROWTYPE; op order_change_operations%ROWTYPE; c order_edit_execution_controls%ROWTYPE;
BEGIN
 SELECT * INTO STRICT r FROM order_edit_admissions WHERE id=target;
 SELECT * INTO STRICT op FROM order_change_operations WHERE order_id=r.order_id AND submission_key=r.submission_key;
 PERFORM f125_reauth_lock(r.order_id,op.id);PERFORM f125_reauth_assert_current(target);
 SELECT * INTO STRICT r FROM order_edit_admissions WHERE id=target;
 SELECT * INTO STRICT op FROM order_change_operations WHERE id=op.id;
 SELECT * INTO STRICT c FROM order_edit_execution_controls WHERE admission_id=target;
 IF r.route<>'REAUTHORIZE' OR r.admission_state<>'ACCEPTED' OR r.closed_at IS NOT NULL OR r.execution_state<>'RECOVERY_PENDING'
  OR NOT f125_reauth_is_owned(r.order_id,op.id) OR op.state<>'ABORTED' OR op.switch_decided_at IS NOT NULL
  OR op.application_xid IS NOT NULL OR c.active_attempt_id IS NOT NULL OR c.version<>expected_version
  OR NOT EXISTS(SELECT 1 FROM order_change_financial_requests q JOIN order_change_request_dispatches d ON d.request_id=q.id
   WHERE q.operation_id=op.id AND q.request_kind='NEW_ABORT' AND d.state='OBSERVED') THEN
  RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Only an observed owned abort may be parked for closure'; END IF;
 PERFORM f125_execution_recover(target,expected_version,'REVIEW','REAUTHORIZATION_ABORTED');
END;
$$;

-- V113 with only ABORT_UNKNOWN added to the observed new-authorization cancel alternative: when the cancel response
-- was lost, the cancel is later observed (GET) while the operation is ABORT_UNKNOWN, and its stock must be returned
-- in that same transaction (the proof rows required are unchanged).
CREATE OR REPLACE FUNCTION f125_reauth_inventory_update() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE r order_edit_admissions%ROWTYPE; op order_change_operations%ROWTYPE; m stock_movements%ROWTYPE;
BEGIN
 SELECT * INTO STRICT r FROM order_edit_admissions WHERE id=NEW.admission_id;
 PERFORM f125_execution_check_runtime(r.id);PERFORM f125_financial_assert_saved(r.id);
 IF r.route<>'REAUTHORIZE' OR r.closed_at IS NOT NULL OR (NEW.after_quantity-NEW.before_quantity)<=0
 OR (to_jsonb(NEW)-ARRAY['operation_id','reservation_state','hold_movement_id','release_movement_id','held_at','consumed_at','released_at','reserve_quantity','release_quantity'])
 IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['operation_id','reservation_state','hold_movement_id','release_movement_id','held_at','consumed_at','released_at','reserve_quantity','release_quantity'])
 OR NOT f125_reauth_is_owned(r.order_id,NEW.operation_id) THEN
 RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Inventory plan context immutable or unowned'; END IF;
 SELECT * INTO STRICT op FROM order_change_operations WHERE id=NEW.operation_id;
 IF OLD.reservation_state IS NULL AND NEW.reservation_state='HELD' THEN
 IF r.execution_state<>'OBSERVING' OR op.state<>'RESERVED' OR op.new_payment_id IS NOT NULL
 OR EXISTS(SELECT 1 FROM order_change_financial_requests WHERE operation_id=op.id) THEN
 RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Hold requires reserved operation before financial POST'; END IF;
 PERFORM f125_reauth_require_owner(r.id,c.active_attempt_id,c.fencing_token,c.version,op.id) FROM order_edit_execution_controls c WHERE c.admission_id=r.id;
 SELECT * INTO STRICT m FROM stock_movements WHERE id=NEW.hold_movement_id;
 IF ROW(m.product_id,m.order_id,m.movement_type,m.quantity,m.reason,m.stock_after)
 IS DISTINCT FROM ROW(NEW.product_id,r.order_id,'ORDER_CHANGE_RESERVATION'::varchar,-(NEW.after_quantity-NEW.before_quantity),'order_change='||op.id::text,m.stock_before-(NEW.after_quantity-NEW.before_quantity))
 OR NEW.held_at IS NULL THEN RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Hold movement proof mismatch'; END IF;
 ELSIF OLD.reservation_state='HELD' AND NEW.reservation_state IN ('CONSUMED','RELEASED') THEN
 IF ROW(NEW.operation_id,NEW.hold_movement_id,NEW.held_at) IS DISTINCT FROM ROW(OLD.operation_id,OLD.hold_movement_id,OLD.held_at) THEN
 RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Hold proof immutable'; END IF;
 IF NEW.reservation_state='CONSUMED' THEN
 IF r.execution_state<>'APPLYING' OR op.application_xid IS DISTINCT FROM pg_current_xact_id() OR op.state NOT IN ('COMMIT_PENDING','COMPLETED') THEN
 RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Consume requires atomic application'; END IF;
 ELSE
 IF op.switch_decided_at IS NOT NULL OR NOT (
 (f125_failure_business_proof(r.id) AND op.state='ABORTED' AND NEW.released_at IS NOT NULL) OR
 (f144_expired_proof(r.id) AND op.state='ABORTED' AND NEW.released_at IS NOT NULL) OR
 (op.state='RESERVED' AND op.new_payment_id IS NULL
 AND NOT EXISTS(SELECT 1 FROM order_change_financial_requests q WHERE q.operation_id=op.id)
 AND NOT EXISTS(SELECT 1 FROM payment_transactions t WHERE t.order_change_operation_id=op.id))
 OR (op.state IN ('ABORTING','ABORT_UNKNOWN','ABORTED')
 AND EXISTS(SELECT 1 FROM payments oldp WHERE oldp.id=r.base_payment_id AND oldp.order_id=r.order_id
 AND oldp.status='AUTHORIZED' AND oldp.amount=r.authorized_amount)
 AND EXISTS(SELECT 1 FROM payments p JOIN payment_transactions t ON t.payment_id=p.id
 JOIN order_change_financial_requests q ON q.transaction_id=t.id AND q.operation_id=op.id
 JOIN order_change_request_dispatches d ON d.request_id=q.id
 WHERE p.id=op.new_payment_id AND p.order_id=r.order_id AND p.status='CANCELLED' AND p.amount=r.after_amount
 AND p.provider='PAYJP' AND p.payment_method='CARD' AND p.provider_payment_id IS NOT NULL
 AND t.order_change_operation_id=op.id AND t.order_change_order_id=r.order_id
 AND t.purpose='ORDER_CHANGE_NEW_AUTH_ABORT' AND t.transaction_type='CANCEL' AND t.status='SUCCEEDED'
 AND t.completed_at IS NOT NULL AND t.provider_transaction_id=p.provider_payment_id AND t.amount=r.after_amount
 AND t.order_content_revision=r.base_content_revision AND q.order_id=r.order_id AND q.payment_id=p.id
 AND q.request_kind='NEW_ABORT' AND q.purpose=t.purpose AND q.transaction_type=t.transaction_type
 AND q.amount=t.amount AND q.provider_flow_id=p.provider_payment_id AND d.state='OBSERVED'
 AND EXISTS(SELECT 1 FROM payment_transactions auth JOIN order_change_financial_requests create_request
 ON create_request.transaction_id=auth.id AND create_request.operation_id=op.id
 JOIN order_change_request_dispatches create_dispatch ON create_dispatch.request_id=create_request.id
 WHERE auth.order_change_operation_id=op.id AND auth.payment_id=p.id AND auth.purpose='ORDER_CHANGE_AUTHORIZATION'
 AND auth.transaction_type='AUTHORIZE' AND auth.status='SUCCEEDED' AND auth.completed_at IS NOT NULL
 AND auth.provider_transaction_id=p.provider_payment_id AND auth.amount=r.after_amount
 AND auth.order_content_revision=r.base_content_revision+1 AND create_request.request_kind='CREATE'
 AND create_dispatch.state='OBSERVED'))
 AND NOT EXISTS(SELECT 1 FROM payment_transactions t WHERE t.order_change_operation_id=op.id
 AND (t.purpose='ORDER_CHANGE_OLD_AUTH_CANCEL' OR t.status='PENDING'))
 AND NOT EXISTS(SELECT 1 FROM order_change_financial_requests q WHERE q.operation_id=op.id AND q.request_kind='OLD_CANCEL'))
 OR (op.state IN ('AUTHORIZING','AUTH_UNKNOWN','REQUIRES_ACTION','ABORTED') AND op.abort_request_id IS NULL
 AND EXISTS(SELECT 1 FROM payments oldp WHERE oldp.id=r.base_payment_id AND oldp.order_id=r.order_id
 AND oldp.status='AUTHORIZED' AND oldp.amount=r.authorized_amount)
 AND EXISTS(SELECT 1 FROM payments p JOIN payment_transactions t ON t.payment_id=p.id
 JOIN order_change_financial_requests q ON q.transaction_id=t.id AND q.operation_id=op.id
 JOIN order_change_request_dispatches d ON d.request_id=q.id
 WHERE p.id=op.new_payment_id AND p.order_id=r.order_id AND p.status='FAILED' AND p.amount=r.after_amount
 AND p.provider='PAYJP' AND p.payment_method='CARD' AND p.provider_payment_id IS NOT NULL
 AND t.order_change_operation_id=op.id AND t.order_change_order_id=r.order_id
 AND t.purpose='ORDER_CHANGE_AUTHORIZATION' AND t.transaction_type='AUTHORIZE'
 AND t.status='FAILED' AND t.failure_code='FLOW_CANCELED' AND t.completed_at IS NOT NULL
 AND t.provider_transaction_id=p.provider_payment_id AND t.amount=r.after_amount
 AND t.order_content_revision=r.base_content_revision+1
 AND q.order_id=r.order_id AND q.payment_id=p.id AND q.request_kind='CREATE'
 AND q.purpose=t.purpose AND q.transaction_type=t.transaction_type AND q.amount=t.amount AND d.state='OBSERVED')
 AND NOT EXISTS(SELECT 1 FROM payment_transactions t WHERE t.order_change_operation_id=op.id
 AND (t.purpose<>'ORDER_CHANGE_AUTHORIZATION' OR t.status<>'FAILED' OR t.failure_code IS DISTINCT FROM 'FLOW_CANCELED'))
 AND NOT EXISTS(SELECT 1 FROM order_change_financial_requests q WHERE q.operation_id=op.id AND q.request_kind<>'CREATE'))
 ) THEN
 RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Release requires unchanged reserved operation or conclusive owned failed authorization'; END IF;
 SELECT * INTO STRICT m FROM stock_movements WHERE id=NEW.release_movement_id;
 IF ROW(m.product_id,m.order_id,m.movement_type,m.quantity,m.reason,m.stock_after)
 IS DISTINCT FROM ROW(NEW.product_id,r.order_id,'ORDER_CHANGE_RELEASE'::varchar,(NEW.after_quantity-NEW.before_quantity),'order_change='||op.id::text,m.stock_before+(NEW.after_quantity-NEW.before_quantity)) THEN
 RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Release movement proof mismatch'; END IF;
 END IF;
 ELSE RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Illegal inventory reservation transition'; END IF;
 RETURN NEW;
END;
$$;


-- V83 with the settled-before-decision alternative added.
CREATE OR REPLACE FUNCTION f128_final_decision_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE op order_change_operations%ROWTYPE; v_deadline TIMESTAMP; db_now TIMESTAMP; unwound BOOLEAN;
BEGIN
    IF TG_OP<>'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE='55000',MESSAGE='Order change final decisions are append-only';
    END IF;
    SELECT * INTO op FROM order_change_operations WHERE id=NEW.operation_id;
    SELECT change_deadline_at INTO v_deadline FROM orders WHERE id=NEW.order_id;
    db_now=timezone('Asia/Tokyo',clock_timestamp());
    -- Feature156: an owned change cancelled after its window, before 14:05, whose admission still waits for closure.
    unwound=op.id IS NOT NULL AND op.state='ABORTED' AND op.switch_decided_at IS NULL AND op.application_xid IS NULL
        AND EXISTS(SELECT 1 FROM order_edit_admissions r WHERE r.order_id=op.order_id AND r.submission_key=op.submission_key
            AND r.route='REAUTHORIZE' AND r.admission_state='ACCEPTED' AND r.closed_at IS NULL
            AND r.execution_state='REVIEW_REQUIRED' AND r.reason_code='REAUTHORIZATION_ABORTED' AND f125_reauth_is_owned(op.order_id,op.id))
        AND NEW.outcome='NOT_ADOPTED' AND NEW.shipping_disposition='HOLD' AND NEW.reason_code='UNWOUND_BEFORE_DECISION';
    IF op.id IS NULL OR op.order_id<>NEW.order_id OR v_deadline IS NULL OR NEW.deadline_at IS DISTINCT FROM v_deadline
        OR db_now<v_deadline+INTERVAL '5 minutes' OR (op.state IN ('COMPLETED','ABORTED') AND NOT unwound)
        OR NEW.operation_state IS DISTINCT FROM op.state OR NEW.operation_version IS DISTINCT FROM op.version
        OR NEW.switch_decided_at IS DISTINCT FROM op.switch_decided_at OR NEW.decision_xid<>pg_current_xact_id() THEN
        RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Order change final decision does not match the locked operation or is not due';
    END IF;
    -- Only an operation with no financial work may be returned to the original order immediately.
    IF NEW.shipping_disposition='ORIGINAL' AND (op.state<>'RESERVED' OR op.new_payment_id IS NOT NULL OR op.abort_request_id IS NOT NULL
            OR EXISTS(SELECT 1 FROM order_change_financial_requests WHERE operation_id=op.id)
            OR EXISTS(SELECT 1 FROM payment_transactions WHERE order_change_operation_id=op.id)) THEN
        RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Unresolved payment work requires a shipping hold';
    END IF;
    NEW.final_at=v_deadline+INTERVAL '5 minutes';NEW.decided_at=db_now;NEW.recorded_at=clock_timestamp();
    RETURN NEW;
END;
$$;

DO $$ DECLARE f RECORD; BEGIN
 FOR f IN SELECT oid::regprocedure signature FROM pg_proc WHERE pronamespace=current_schema()::regnamespace
 AND (proname LIKE 'f156\_%' OR proname IN ('f125_execution_attempt_guard','f125_execution_resolve','f125_reauth_inventory_update')) LOOP
  EXECUTE format('ALTER FUNCTION %s SET search_path TO pg_catalog,%I,pg_temp',f.signature,current_schema());
  EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
 END LOOP;
END $$;
