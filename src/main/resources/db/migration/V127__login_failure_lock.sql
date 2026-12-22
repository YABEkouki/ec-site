-- Feature182: temporary lock after repeated login failures (docs/feature182/login-throttle.md).
--
-- Per account, in the database (survives a restart): failures inside a window are counted; reaching the limit locks
-- the account until login_locked_until, then the count starts again. A successful login clears the count, a customer
-- password reset and a システム管理者 unlock clear the lock. Times are Asia/Tokyo local time like the other columns.
-- Per IP the application counts in memory only (no table).

ALTER TABLE users
    ADD COLUMN login_failure_count INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN login_failure_started_at TIMESTAMP,
    ADD COLUMN login_locked_until TIMESTAMP,
    ADD CONSTRAINT users_login_failure_count_check CHECK (login_failure_count >= 0),
    ADD CONSTRAINT users_login_failure_started_check CHECK (
        (login_failure_count = 0) = (login_failure_started_at IS NULL));

ALTER TABLE admin_accounts
    ADD COLUMN login_failure_count INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN login_failure_started_at TIMESTAMP,
    ADD COLUMN login_locked_until TIMESTAMP,
    ADD CONSTRAINT admin_accounts_login_failure_count_check CHECK (login_failure_count >= 0),
    ADD CONSTRAINT admin_accounts_login_failure_started_check CHECK (
        (login_failure_count = 0) = (login_failure_started_at IS NULL));
