#!/usr/bin/env bash
# Feature158: admin accounts directly in the database, for when the admin screen cannot be used.
#   admin-account.sh create         '<psql connection string as ecsite_app>' <admin username>
#       The first admin of a new environment (システム管理者 with the emergency shipping permission). Other admins are
#       created on the admin screen.
#   admin-account.sh reset-password '<psql connection string as ecsite_app>' <admin username>
#       A new password for an existing admin, for example when every admin has forgotten theirs. Nothing
#       else of the account changes; other admins can also change passwords on the admin screen.
# The admin password is read without echo, hashed by the database (bcrypt, as the application does),
# and never printed or passed as a command argument. The connection password is asked by psql.
set -euo pipefail
export LC_ALL=C   # character ranges below are ASCII ranges in every locale
usage() { echo "Usage: $0 create|reset-password '<connection string>' <admin username>" >&2; exit 2; }
[[ $# -eq 3 ]] || usage
mode=$1
conn=$2
username=$3
[[ $mode == create || $mode == reset-password ]] || usage
[[ $username =~ ^[A-Za-z0-9_.-]{1,100}$ ]] || { echo "Username: letters, digits, _ . - only (up to 100)" >&2; exit 2; }
read -rsp "New admin password (12-100 characters): " password; echo
read -rsp "Again: " again; echo
[[ $password == "$again" ]] || { echo "The two entries differ. Nothing was changed." >&2; exit 1; }
(( ${#password} >= 12 && ${#password} <= 100 )) || { echo "Use 12 to 100 characters." >&2; exit 1; }
# Printable ASCII without quote and backslash, so the value can be handed to psql safely.
printable='^[[:print:]]+$'
[[ $password =~ $printable && $password != *"'"* && $password != *\\* ]] \
    || { echo "Use printable ASCII without ' and \\." >&2; exit 1; }

hash="f158_admin_tools.crypt(:'admin_password', f158_admin_tools.gen_salt('bf', 10))"
now="timezone('Asia/Tokyo', clock_timestamp())"
if [[ $mode == create ]]; then
    change="INSERT INTO admin_accounts (username, password, enabled, created_at, updated_at, emergency_shipping_allowed, role)
VALUES (:'admin_username', $hash, TRUE, $now, $now, TRUE, 'SYSTEM_ADMIN');"
    done_message='Created the admin account.'
else
    # No matching row: \gset fails, psql stops and the transaction is never committed.
    change="UPDATE admin_accounts SET password = $hash, updated_at = $now
WHERE username = :'admin_username' RETURNING enabled AS account_enabled \\gset"
    done_message='Changed the admin password.'
fi

# pgcrypto is created only inside this transaction, in its own schema, and dropped before commit.
if ! psql -X -q -v ON_ERROR_STOP=1 -v admin_username="$username" "$conn" <<SQL
\set admin_password '$password'
BEGIN;
CREATE SCHEMA f158_admin_tools;
CREATE EXTENSION pgcrypto SCHEMA f158_admin_tools;
$change
DROP EXTENSION pgcrypto;
DROP SCHEMA f158_admin_tools;
COMMIT;
\unset admin_password
\echo '$done_message'
\if :{?account_enabled}
\if :account_enabled
\else
\echo 'Note: this account is disabled. Enable it from another admin account, or it cannot log in.'
\endif
\endif
SQL
then
    echo "Nothing was changed. (For reset-password: is there an admin named '$username'? For create: is the name already used?)" >&2
    exit 1
fi
