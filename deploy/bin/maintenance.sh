#!/usr/bin/env bash
# Feature177: turns the maintenance page (deploy/caddy/Caddyfile) on or off. Run as root on the EC2 instance:
#   sudo /opt/ecsite/bin/maintenance.sh on|off|status
# "on" creates <dir>/enabled, "off" removes it; Caddy looks for the file on every request (no reload).
# Only addresses in ECSITE_MAINTENANCE_ALLOW (/etc/caddy/caddy.env) see the site while it is on.
# ECSITE_MAINTENANCE_DIR overrides /etc/caddy/maintenance (deploy/test/maintenance-test.sh).
set -euo pipefail
dir=${ECSITE_MAINTENANCE_DIR:-/etc/caddy/maintenance}
flag=$dir/enabled
usage() { echo "Usage: $0 on|off|status" >&2; exit 2; }
[[ $# -eq 1 ]] || usage
if [[ $1 != status && -z ${ECSITE_MAINTENANCE_DIR:-} && $EUID -ne 0 ]]; then echo "Run as root (sudo)." >&2; exit 1; fi

case $1 in
    on)
        # Without the page Caddy would answer 404 instead of the maintenance page.
        [[ -s $dir/maintenance.html ]] || { echo "Missing $dir/maintenance.html. Nothing was changed." >&2; exit 1; }
        if [[ -e $flag ]]; then echo "Maintenance is already on (since $(date -r "$flag" '+%Y-%m-%d %H:%M:%S %Z'))."; exit 0; fi
        date -u '+%Y-%m-%dT%H:%M:%SZ' > "$flag"
        chmod 644 "$flag"
        echo "Maintenance is ON. Only ECSITE_MAINTENANCE_ALLOW addresses see the site; /health and /webhooks/payjp pass."
        ;;
    off)
        if [[ ! -e $flag ]]; then echo "Maintenance is already off."; exit 0; fi
        rm -f "$flag"
        echo "Maintenance is OFF. Everyone sees the site again."
        ;;
    status)
        if [[ -e $flag ]]; then echo "Maintenance: ON (since $(date -r "$flag" '+%Y-%m-%d %H:%M:%S %Z'))"
        else echo "Maintenance: off"; fi
        allow=$(sed -n 's/^ECSITE_MAINTENANCE_ALLOW=//p' /etc/caddy/caddy.env 2>/dev/null || true)
        echo "Allowed:     ${allow:-(none: nobody sees the site while it is on)}"
        ;;
    *) usage ;;
esac
