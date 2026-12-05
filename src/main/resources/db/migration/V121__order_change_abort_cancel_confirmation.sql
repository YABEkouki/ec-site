-- Feature156-C: an owned order change whose sent new-authorization cancel was read with evidence the application refused
-- (MANUAL_REVIEW / CANCEL_FLOW_EVIDENCE_MISMATCH) had no exit (docs/feature156/after-window-continuation.md, ch.10-11).
--
-- Found with order 4: PAY.JP reads a canceled authorization with amount_received=null, which the application required to
-- be 0 (fixed in 156-B). The cancel was sent and PAY.JP canceled the flow, but the change stopped in MANUAL_REVIEW.
--
-- After an administrator read the new Payment Flow as canceled for exactly this change (a GET; nothing is sent), one
-- transaction records an append-only proof row and returns the change to ABORT_UNKNOWN: "the sent cancel awaits its
-- observed result". From there the existing GET-only paths finish it (cancel observed, stock returned, ABORTED), the
-- Feature156-A park and the 14:05 decision (UNWOUND_BEFORE_DECISION, or NOT_ADOPTED if already decided) close the
-- admission. No new terminal state, no new admission reason. Lock order: runtime, order, operations, payments, ...
-- (f125_reauth_lock). No function sets timezone. No card data or client secret is kept.

CREATE TABLE order_change_abort_confirmations (
    operation_id UUID PRIMARY KEY REFERENCES order_change_operations(id),
    order_id BIGINT NOT NULL REFERENCES orders(id),
    admission_id UUID NOT NULL UNIQUE REFERENCES order_edit_admissions(id),
    new_payment_id BIGINT NOT NULL UNIQUE REFERENCES payments(id),
    abort_request_id BIGINT NOT NULL UNIQUE REFERENCES order_change_financial_requests(id),
    requested_by_account_id BIGINT NOT NULL CHECK (requested_by_account_id > 0),
    requested_by_username VARCHAR(100) NOT NULL CHECK (length(btrim(requested_by_username)) > 0),
    internal_note VARCHAR(500),
    observation JSONB NOT NULL,
    recording_xid XID8 NOT NULL DEFAULT pg_current_xact_id(),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX idx_order_change_abort_confirmations_order ON order_change_abort_confirmations(order_id);
REVOKE ALL ON order_change_abort_confirmations FROM PUBLIC;

-- The single eligibility rule, shared by the application and the guards below.
CREATE FUNCTION f156_abort_confirmable(target UUID) RETURNS BOOLEAN LANGUAGE SQL VOLATILE AS $$
 SELECT EXISTS(SELECT 1 FROM order_change_operations op
 JOIN orders o ON o.id=op.order_id
 JOIN order_edit_admissions r ON r.order_id=op.order_id AND r.submission_key=op.submission_key
 JOIN order_edit_execution_controls c ON c.admission_id=r.id
 JOIN payments p ON p.id=op.new_payment_id AND p.order_id=op.order_id
 JOIN payments oldp ON oldp.id=op.old_payment_id AND oldp.order_id=op.order_id
 JOIN payment_transactions auth ON auth.payment_id=p.id AND auth.order_change_operation_id=op.id AND auth.purpose='ORDER_CHANGE_AUTHORIZATION'
 JOIN payment_transactions t ON t.payment_id=p.id AND t.order_change_operation_id=op.id AND t.purpose='ORDER_CHANGE_NEW_AUTH_ABORT'
 JOIN order_change_financial_requests cq ON cq.operation_id=op.id AND cq.transaction_id=auth.id AND cq.request_kind='CREATE'
 JOIN order_change_request_dispatches cd ON cd.request_id=cq.id AND cd.state='OBSERVED'
 JOIN order_change_financial_requests q ON q.operation_id=op.id AND q.transaction_id=t.id AND q.request_kind='NEW_ABORT'
 JOIN order_change_request_dispatches d ON d.request_id=q.id AND d.state='STARTED'
 WHERE op.id=target AND o.status='ORDERED' AND o.shipping_preparation_started_at IS NULL AND o.active_payment_id=oldp.id
 AND op.execution_version=1 AND op.execution_route='REAUTHORIZE' AND f125_reauth_is_owned(op.order_id,op.id)
 AND op.state='MANUAL_REVIEW' AND op.financial_review_reason='CANCEL_FLOW_EVIDENCE_MISMATCH'
 AND op.switch_decided_at IS NULL AND op.application_xid IS NULL AND op.content_change_history_id IS NULL AND op.abort_request_id IS NULL
 AND r.route='REAUTHORIZE' AND r.admission_state='ACCEPTED' AND r.execution_state='RECOVERY_PENDING'
 AND r.closed_at IS NULL AND r.applied_operation_id IS NULL
 AND c.active_attempt_id IS NULL
 AND f125_runtime_available()
 AND EXISTS(SELECT 1 FROM order_edit_runtime_control rc WHERE rc.id=1 AND rc.generation_id=r.db_generation_id)
 AND p.provider='PAYJP' AND p.payment_method='CARD' AND p.status='AUTHORIZED' AND p.amount=r.after_amount
 AND p.provider_payment_id ~ '^pfw_[A-Za-z0-9_-]{1,251}$'
 AND oldp.id=r.base_payment_id AND oldp.status='AUTHORIZED' AND oldp.amount=r.authorized_amount
 AND auth.transaction_type='AUTHORIZE' AND auth.status='SUCCEEDED' AND auth.amount=r.after_amount
 AND auth.provider_transaction_id=p.provider_payment_id
 AND t.transaction_type='CANCEL' AND t.status='PENDING' AND t.amount=r.after_amount
 AND (SELECT count(*) FROM payment_transactions y WHERE y.payment_id=p.id OR y.order_change_operation_id=op.id)=2
 AND (SELECT count(*) FROM order_change_financial_requests y WHERE y.operation_id=op.id)=2
 AND NOT EXISTS(SELECT 1 FROM order_edit_failure_closure_controls y WHERE y.admission_id=r.id)
 AND NOT EXISTS(SELECT 1 FROM order_change_expired_closures y WHERE y.operation_id=op.id OR y.admission_id=r.id)
 AND NOT EXISTS(SELECT 1 FROM order_change_flow_closures y WHERE y.operation_id=op.id)
 AND NOT EXISTS(SELECT 1 FROM order_change_abort_confirmations y WHERE y.operation_id=op.id)
 AND EXISTS(SELECT 1 FROM order_edit_inventory_plans ip WHERE ip.admission_id=r.id AND ip.reserve_quantity>0)
 AND NOT EXISTS(SELECT 1 FROM order_edit_inventory_plans ip WHERE ip.admission_id=r.id AND ip.reserve_quantity>0
   AND (ip.reservation_state IS DISTINCT FROM 'HELD' OR ip.operation_id IS DISTINCT FROM op.id)));
$$;

CREATE FUNCTION f156_abort_confirmation_insert() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE op order_change_operations%ROWTYPE; r order_edit_admissions%ROWTYPE; p payments%ROWTYPE;
 q order_change_financial_requests%ROWTYPE; o JSONB;
BEGIN
 IF TG_OP<>'INSERT' THEN RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Abort cancel confirmation is append only'; END IF;
 SELECT * INTO STRICT op FROM order_change_operations WHERE id=NEW.operation_id;
 PERFORM f125_reauth_lock(op.order_id,op.id);
 SELECT * INTO STRICT op FROM order_change_operations WHERE id=NEW.operation_id;
 SELECT * INTO STRICT r FROM order_edit_admissions WHERE order_id=op.order_id AND submission_key=op.submission_key;
 SELECT * INTO STRICT p FROM payments WHERE id=op.new_payment_id;
 SELECT * INTO STRICT q FROM order_change_financial_requests WHERE operation_id=op.id AND request_kind='NEW_ABORT';
 o=NEW.observation;
 IF NOT f156_abort_confirmable(op.id)
 OR ROW(NEW.order_id,NEW.admission_id,NEW.new_payment_id,NEW.abort_request_id) IS DISTINCT FROM ROW(op.order_id,r.id,p.id,q.id)
 OR NEW.recording_xid<>pg_current_xact_id() OR NEW.recorded_at>clock_timestamp() THEN
  RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Abort cancel confirmation requires a sent cancel stopped by refused evidence'; END IF;
 -- The new Payment Flow was read as canceled with nothing received and nothing capturable, for exactly this order and change.
 IF jsonb_typeof(o) IS DISTINCT FROM 'object'
 OR (SELECT array_agg(k ORDER BY k) FROM jsonb_object_keys(o) k) IS DISTINCT FROM
  ARRAY['amount','amountCapturable','amountReceived','canceledAt','captureMethod','currency','flow','livemode','operation','order','status']
 OR o->>'flow' IS DISTINCT FROM p.provider_payment_id OR o->>'status' IS DISTINCT FROM 'canceled'
 OR o->'amount' IS DISTINCT FROM to_jsonb(r.after_amount) OR o->>'currency' IS DISTINCT FROM 'jpy' OR o->>'captureMethod' IS DISTINCT FROM 'manual'
 OR o->'livemode' IS DISTINCT FROM to_jsonb(q.mode='LIVE')
 OR o->>'order' IS DISTINCT FROM op.order_id::text OR o->>'operation' IS DISTINCT FROM op.id::text
 OR (jsonb_typeof(o->'amountReceived')<>'null' AND o->'amountReceived' IS DISTINCT FROM '0'::jsonb)
 OR o->'amountCapturable' IS DISTINCT FROM '0'::jsonb
 OR jsonb_typeof(o->'canceledAt') IS DISTINCT FROM 'string' OR (o->>'canceledAt')::timestamptz>clock_timestamp() THEN
  RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Abort cancel confirmation requires the canceled Payment Flow of this change'; END IF;
 RETURN NEW;
END;
$$;
CREATE TRIGGER abort_confirmation_insert BEFORE INSERT OR UPDATE OR DELETE ON order_change_abort_confirmations
    FOR EACH ROW EXECUTE FUNCTION f156_abort_confirmation_insert();
CREATE TRIGGER abort_confirmation_truncate BEFORE TRUNCATE ON order_change_abort_confirmations EXECUTE FUNCTION f125_failure_no_truncate();

-- This MANUAL_REVIEW is left only by its proof, recorded in the same transaction, and only to ABORT_UNKNOWN.
CREATE FUNCTION f156_abort_review_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF OLD.state='MANUAL_REVIEW' AND OLD.financial_review_reason='CANCEL_FLOW_EVIDENCE_MISMATCH' AND OLD.execution_version IS NOT NULL
 AND OLD.execution_route='REAUTHORIZE' AND NEW.state<>'MANUAL_REVIEW'
 AND (NEW.state<>'ABORT_UNKNOWN' OR NEW.financial_review_reason IS NOT NULL OR NEW.version<>OLD.version+1
  OR NOT EXISTS(SELECT 1 FROM order_change_abort_confirmations x WHERE x.operation_id=OLD.id AND x.recording_xid=pg_current_xact_id())) THEN
  RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='A refused cancel evidence review is left only by its administrator confirmation';
 END IF;
 RETURN NEW;
END;
$$;
CREATE TRIGGER f156_abort_review_operation BEFORE UPDATE OF state ON order_change_operations
    FOR EACH ROW WHEN (NEW.state IS DISTINCT FROM OLD.state) EXECUTE FUNCTION f156_abort_review_guard();

-- The only writer of the proof. Replays return false. Nothing here contacts the provider.
CREATE FUNCTION f156_confirm_abort(target UUID, observed JSONB, account BIGINT, username TEXT, note TEXT) RETURNS BOOLEAN LANGUAGE plpgsql AS $$
DECLARE op order_change_operations%ROWTYPE; r order_edit_admissions%ROWTYPE; q order_change_financial_requests%ROWTYPE;
BEGIN
 SELECT * INTO STRICT op FROM order_change_operations WHERE id=target;
 PERFORM f125_reauth_lock(op.order_id,op.id);
 IF EXISTS(SELECT 1 FROM order_change_abort_confirmations WHERE operation_id=target) THEN RETURN false; END IF;
 SELECT * INTO STRICT op FROM order_change_operations WHERE id=target;
 SELECT * INTO STRICT r FROM order_edit_admissions WHERE order_id=op.order_id AND submission_key=op.submission_key;
 SELECT * INTO STRICT q FROM order_change_financial_requests WHERE operation_id=op.id AND request_kind='NEW_ABORT';
 INSERT INTO order_change_abort_confirmations(operation_id,order_id,admission_id,new_payment_id,abort_request_id,
  requested_by_account_id,requested_by_username,internal_note,observation)
 VALUES(op.id,op.order_id,r.id,op.new_payment_id,q.id,account,username,note,observed);
 UPDATE order_change_operations SET state='ABORT_UNKNOWN',financial_review_reason=NULL,version=version+1,
  updated_at=timezone('Asia/Tokyo',clock_timestamp()) WHERE id=op.id AND version=op.version AND state='MANUAL_REVIEW';
 IF NOT FOUND THEN RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Order change changed before the abort cancel confirmation'; END IF;
 RETURN true;
END;
$$;

DO $$ DECLARE f RECORD; BEGIN
 FOR f IN SELECT oid::regprocedure signature FROM pg_proc WHERE pronamespace=current_schema()::regnamespace
 AND proname IN ('f156_abort_confirmable','f156_abort_confirmation_insert','f156_abort_review_guard','f156_confirm_abort') LOOP
  EXECUTE format('ALTER FUNCTION %s SET search_path TO pg_catalog,%I,pg_temp',f.signature,current_schema());
  EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
 END LOOP;
END $$;
