-- Feature184-A: inquiries sent from the contact form (/contact). Guests may send them, so user_id is optional.
-- Staff reply from their own mail client; the table keeps only the handling state and an internal memo.
CREATE TABLE contact_inquiries (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT REFERENCES users(id),
    name VARCHAR(100) NOT NULL CHECK (btrim(name) <> ''),
    email VARCHAR(254) NOT NULL CHECK (btrim(email) <> ''),
    category VARCHAR(20) NOT NULL CHECK (category IN ('ORDER', 'PRODUCT', 'ACCOUNT', 'OTHER')),
    -- As typed by the customer (digits only); not a foreign key, a wrong number must still be accepted.
    order_number VARCHAR(18) CHECK (order_number ~ '^[0-9]{1,18}$'),
    body VARCHAR(2000) NOT NULL CHECK (btrim(body) <> ''),
    received_at TIMESTAMP NOT NULL,

    status VARCHAR(20) NOT NULL DEFAULT 'NEW' CHECK (status IN ('NEW', 'IN_PROGRESS', 'DONE')),
    assignee_admin_account_id BIGINT REFERENCES admin_accounts(id),
    staff_memo VARCHAR(2000),
    version INTEGER NOT NULL DEFAULT 0 CHECK (version >= 0),
    updated_at TIMESTAMP NOT NULL,
    updated_by_admin_account_id BIGINT REFERENCES admin_accounts(id),

    -- Mail to the operations staff (number and category only, never the text).
    notification_state VARCHAR(20) NOT NULL DEFAULT 'PENDING'
        CHECK (notification_state IN ('PENDING', 'SENT', 'FAILED', 'UNKNOWN', 'EXPIRED')),
    notification_attempts INTEGER NOT NULL DEFAULT 0 CHECK (notification_attempts >= 0),
    notification_failure_code VARCHAR(40),
    notified_at TIMESTAMP,
    CHECK ((notification_state = 'SENT') = (notified_at IS NOT NULL))
);

CREATE INDEX contact_inquiries_status_received ON contact_inquiries (status, received_at DESC);
CREATE INDEX contact_inquiries_notification_pending ON contact_inquiries (id) WHERE notification_state = 'PENDING';
