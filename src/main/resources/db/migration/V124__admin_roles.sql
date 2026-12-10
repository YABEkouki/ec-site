-- Feature163: three administrator roles (docs/feature163/admin-roles.md).
--
--   OPERATOR      運用担当者   daily order / shipping work, products, announcements, customer support
--   ADMIN         業務管理者   + payment-moving actions, payment menus, operations, sales
--   SYSTEM_ADMIN  システム管理者 + administrator accounts (role, emergency shipping permission, enabled)
--
-- Every existing administrator becomes SYSTEM_ADMIN so nobody loses access. An account inserted without a role
-- gets the weakest one. The emergency shipping permission (V97) stays a separate column; only ADMIN and
-- SYSTEM_ADMIN may hold it. Role changes are recorded like the permission changes: by trigger only, append-only.
-- An application change names the acting administrator through the transaction-local setting
-- ecsite.actor_admin_account_id; a change made directly with SQL leaves it NULL (the database user is kept).
-- At least one enabled SYSTEM_ADMIN must remain.

ALTER TABLE admin_accounts ADD COLUMN role VARCHAR(20);
UPDATE admin_accounts SET role = 'SYSTEM_ADMIN';
ALTER TABLE admin_accounts
    ALTER COLUMN role SET NOT NULL,
    ALTER COLUMN role SET DEFAULT 'OPERATOR',
    ADD CONSTRAINT admin_accounts_role_check CHECK (role IN ('OPERATOR', 'ADMIN', 'SYSTEM_ADMIN')),
    ADD CONSTRAINT admin_accounts_emergency_role_check
        CHECK (NOT emergency_shipping_allowed OR role IN ('ADMIN', 'SYSTEM_ADMIN'));

CREATE FUNCTION f163_actor_admin_account_id() RETURNS BIGINT LANGUAGE plpgsql STABLE AS $$
DECLARE
    v TEXT := current_setting('ecsite.actor_admin_account_id', true);
BEGIN
    IF v IS NULL OR v = '' THEN
        RETURN NULL;
    END IF;
    RETURN v::BIGINT;
END;
$$;

-- Role history ---------------------------------------------------------------------------------------------

CREATE TABLE admin_role_histories (
    id BIGSERIAL PRIMARY KEY,
    admin_account_id BIGINT NOT NULL REFERENCES admin_accounts(id) ON DELETE RESTRICT,
    role VARCHAR(20) NOT NULL CHECK (role IN ('OPERATOR', 'ADMIN', 'SYSTEM_ADMIN')),
    changed_at TIMESTAMP NOT NULL,
    changed_by_db_user TEXT NOT NULL,
    changed_by_admin_account_id BIGINT REFERENCES admin_accounts(id) ON DELETE RESTRICT
);
CREATE INDEX idx_admin_role_histories_admin ON admin_role_histories(admin_account_id, id);

-- The rows the migration itself gives (existing accounts become SYSTEM_ADMIN).
INSERT INTO admin_role_histories(admin_account_id, role, changed_at, changed_by_db_user)
SELECT id, role, timezone('Asia/Tokyo', clock_timestamp()), current_user FROM admin_accounts ORDER BY id;

CREATE FUNCTION f163_role_history_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' AND pg_trigger_depth() > 1 THEN
        NEW.changed_at := timezone('Asia/Tokyo', clock_timestamp());
        NEW.changed_by_db_user := current_user;
        NEW.changed_by_admin_account_id := f163_actor_admin_account_id();
        RETURN NEW;
    END IF;
    RAISE EXCEPTION USING ERRCODE='55000',
        MESSAGE='Admin role history is written by the admin account trigger only and is append-only';
END;
$$;
CREATE TRIGGER f163_role_history_guard BEFORE INSERT OR UPDATE OR DELETE ON admin_role_histories
    FOR EACH ROW EXECUTE FUNCTION f163_role_history_guard();
CREATE TRIGGER f163_role_history_truncate BEFORE TRUNCATE ON admin_role_histories
    FOR EACH STATEMENT EXECUTE FUNCTION f163_role_history_guard();

CREATE FUNCTION f163_role_audit() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' OR NEW.role IS DISTINCT FROM OLD.role THEN
        INSERT INTO admin_role_histories(admin_account_id, role, changed_at, changed_by_db_user)
        VALUES (NEW.id, NEW.role, timezone('Asia/Tokyo', clock_timestamp()), current_user);
    END IF;
    RETURN NULL;
END;
$$;
CREATE TRIGGER f163_role_audit AFTER INSERT OR UPDATE OF role ON admin_accounts
    FOR EACH ROW EXECUTE FUNCTION f163_role_audit();

-- Emergency shipping permission history: who changed it from the screen -----------------------------------

ALTER TABLE admin_emergency_shipping_permission_histories
    ADD COLUMN changed_by_admin_account_id BIGINT REFERENCES admin_accounts(id) ON DELETE RESTRICT;

CREATE OR REPLACE FUNCTION f136_permission_history_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' AND pg_trigger_depth() > 1 THEN
        NEW.changed_at := timezone('Asia/Tokyo', clock_timestamp());
        NEW.changed_by_db_user := current_user;
        NEW.changed_by_admin_account_id := f163_actor_admin_account_id();
        RETURN NEW;
    END IF;
    RAISE EXCEPTION USING ERRCODE='55000',
        MESSAGE='Emergency shipping permission history is written by the admin account trigger only and is append-only';
END;
$$;

-- At least one enabled SYSTEM_ADMIN ------------------------------------------------------------------------

CREATE FUNCTION f163_keep_system_admin() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.role = 'SYSTEM_ADMIN' AND OLD.enabled
        AND (TG_OP = 'DELETE' OR NEW.role <> 'SYSTEM_ADMIN' OR NOT NEW.enabled) THEN
        -- Serialise concurrent demotions: the second waits, then sees the first one's commit.
        PERFORM pg_advisory_xact_lock(hashtext('f163_keep_system_admin'));
        IF NOT EXISTS (SELECT 1 FROM admin_accounts WHERE role = 'SYSTEM_ADMIN' AND enabled) THEN
            RAISE EXCEPTION USING ERRCODE='23514',
                MESSAGE='At least one enabled SYSTEM_ADMIN administrator must remain',
                CONSTRAINT='f163_keep_system_admin';
        END IF;
    END IF;
    RETURN NULL;
END;
$$;
CREATE TRIGGER f163_keep_system_admin AFTER UPDATE OF role, enabled OR DELETE ON admin_accounts
    FOR EACH ROW EXECUTE FUNCTION f163_keep_system_admin();
