-- Feature158-B2: audit runs left RUNNING by a stopped process are closed at the next start
-- with error code PROCESS_STOPPED. Notification items copy the run's error code, so allow it.
ALTER TABLE payment_audit_notification_items
    DROP CONSTRAINT chk_payment_audit_notification_items_error;
ALTER TABLE payment_audit_notification_items
    ADD CONSTRAINT chk_payment_audit_notification_items_error CHECK (error_code IS NULL OR error_code IN
        ('ALL_ITEMS_FAILED', 'CANDIDATE_FETCH_FAILED', 'EXECUTION_ABORTED', 'ITEM_FAILURE', 'PROCESS_STOPPED'));
