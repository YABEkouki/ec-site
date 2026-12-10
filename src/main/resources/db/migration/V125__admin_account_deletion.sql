-- Feature164: deleting administrator accounts (docs/feature164/admin-delete.md).
--
-- A deleted account keeps its row: 13 tables refer to administrators and the role / permission histories (V97, V124)
-- forbid a physical delete. Deletion is irreversible and only a システム管理者 performs it on the account screen.
--   * a deleted account is disabled, has no emergency shipping permission and is not SYSTEM_ADMIN
--     (demote a システム管理者 first); the acting administrator is recorded
--   * a deleted row cannot be changed any more (its username therefore stays taken: no reuse)
--   * no order can be assigned to a deleted account; the deletion unassigns its orders in the same transaction

ALTER TABLE admin_accounts
    ADD COLUMN deleted_at TIMESTAMP,
    ADD COLUMN deleted_by_admin_account_id BIGINT REFERENCES admin_accounts(id) ON DELETE RESTRICT,
    ADD CONSTRAINT admin_accounts_deleted_state_check CHECK (
        deleted_at IS NULL
        OR (NOT enabled
            AND NOT emergency_shipping_allowed
            AND role <> 'SYSTEM_ADMIN'
            AND deleted_by_admin_account_id IS NOT NULL)),
    ADD CONSTRAINT admin_accounts_deleted_by_check CHECK (
        (deleted_at IS NULL) = (deleted_by_admin_account_id IS NULL));

CREATE FUNCTION f164_deleted_account_frozen() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.deleted_at IS NOT NULL THEN
        RAISE EXCEPTION USING ERRCODE='55000',
            MESSAGE='A deleted administrator account cannot be changed',
            CONSTRAINT='f164_deleted_account_frozen';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER f164_deleted_account_frozen BEFORE UPDATE ON admin_accounts
    FOR EACH ROW EXECUTE FUNCTION f164_deleted_account_frozen();

-- FOR SHARE makes an assignment wait for a deletion in progress (which holds the account row FOR UPDATE) and then
-- see it; a deletion that starts later waits for the assignment and then unassigns the order it finds.
CREATE FUNCTION f164_assignee_not_deleted() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    v_deleted TIMESTAMP;
BEGIN
    IF NEW.assigned_admin_account_id IS NULL
        OR (TG_OP = 'UPDATE' AND NEW.assigned_admin_account_id IS NOT DISTINCT FROM OLD.assigned_admin_account_id) THEN
        RETURN NEW;
    END IF;
    SELECT deleted_at INTO v_deleted FROM admin_accounts WHERE id = NEW.assigned_admin_account_id FOR SHARE;
    IF v_deleted IS NOT NULL THEN
        RAISE EXCEPTION USING ERRCODE='23514',
            MESSAGE='An order cannot be assigned to a deleted administrator account',
            CONSTRAINT='f164_assignee_not_deleted';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER f164_assignee_not_deleted BEFORE INSERT OR UPDATE OF assigned_admin_account_id ON orders
    FOR EACH ROW EXECUTE FUNCTION f164_assignee_not_deleted();
