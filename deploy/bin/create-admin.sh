#!/usr/bin/env bash
# Feature158-B: create an admin account directly in the database (the first admin of a new environment,
# or when no admin can log in). Other admins are created on the admin screen.
# Usage: create-admin.sh '<psql connection string as ecsite_app>' <admin username>
# The admin password is read without echo, hashed by the database (bcrypt, as the application does),
# and never printed or passed as a command argument. The connection password is asked by psql.
set -euo pipefail
export LC_ALL=C   # character ranges below are ASCII ranges in every locale
[[ $# -eq 2 ]] || { echo "Usage: $0 '<connection string>' <admin username>" >&2; exit 2; }
conn=$1
username=$2
[[ $username =~ ^[A-Za-z0-9_.-]{1,100}$ ]] || { echo "Username: letters, digits, _ . - only (up to 100)" >&2; exit 2; }
read -rsp "New admin password (12-100 characters): " password; echo
read -rsp "Again: " again; echo
[[ $password == "$again" ]] || { echo "The two entries differ. Nothing was changed." >&2; exit 1; }
(( ${#password} >= 12 && ${#password} <= 100 )) || { echo "Use 12 to 100 characters." >&2; exit 1; }
# Printable ASCII without quote and backslash, so the value can be handed to psql safely.
printable='^[[:print:]]+$'
[[ $password =~ $printable && $password != *"'"* && $password != *\\* ]] \
    || { echo "Use printable ASCII without ' and \\." >&2; exit 1; }

# pgcrypto is created only inside this transaction, in its own schema, and dropped before commit.
psql -X -q -v ON_ERROR_STOP=1 -v admin_username="$username" "$conn" <<SQL
\set admin_password '$password'
BEGIN;
CREATE SCHEMA f158_admin_tools;
CREATE EXTENSION pgcrypto SCHEMA f158_admin_tools;
INSERT INTO admin_accounts (username, password, enabled, created_at, updated_at, emergency_shipping_allowed)
VALUES (:'admin_username',
        f158_admin_tools.crypt(:'admin_password', f158_admin_tools.gen_salt('bf', 10)),
        TRUE, timezone('Asia/Tokyo', clock_timestamp()), timezone('Asia/Tokyo', clock_timestamp()), TRUE);
DROP EXTENSION pgcrypto;
DROP SCHEMA f158_admin_tools;
COMMIT;
\unset admin_password
\echo 'Created the admin account.'
SQL
