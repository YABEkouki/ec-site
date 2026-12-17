#!/usr/bin/env bash
# Feature177: runs the real deploy/caddy/Caddyfile on http://127.0.0.1 with a fake application, and
# deploy/bin/maintenance.sh against a throwaway folder. Nothing reaches the internet.
# Usage: CADDY=/path/to/caddy deploy/test/maintenance-test.sh   (use the version the server runs, 2.11.9)
set -uo pipefail
src=$(cd "$(dirname "$0")/../.." && pwd)
caddy=${CADDY:-$(command -v caddy || true)}
[[ -x $caddy ]] || { echo "Set CADDY to a caddy binary (the version on the server)." >&2; exit 2; }
t=$(mktemp -d)
pids=()
cleanup() { for p in "${pids[@]}"; do kill "$p" 2> /dev/null; done; wait 2> /dev/null; rm -rf "$t"; }
trap cleanup EXIT
fails=0
pass() { echo "PASS $1"; }
fail() { echo "FAIL $1"; fails=$((fails + 1)); }
free_port() { python3 -I -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])'; }

# ---- fake application: answers "APP <method> <path>" with 200
app_port=$(free_port)
cat > "$t/app.py" <<'PY'
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer
class H(BaseHTTPRequestHandler):
    def answer(self):
        n = int(self.headers.get('Content-Length') or 0)
        if n: self.rfile.read(n)
        body = f"APP {self.command} {self.path}".encode()
        self.send_response(200); self.send_header('Content-Length', str(len(body))); self.end_headers()
        self.wfile.write(body)
    do_GET = do_POST = answer
    def log_message(self, *a): pass
HTTPServer(('127.0.0.1', int(sys.argv[1])), H).serve_forever()
PY
start_app() { python3 -I "$t/app.py" "$app_port" & app_pid=$!; pids+=("$app_pid"); sleep 0.5; }
start_app

# ---- maintenance folder as on the server
mdir=$t/maintenance
mkdir -p "$mdir"
cp "$src/deploy/caddy/maintenance.html" "$mdir/"

# start_caddy <allow or "-" for unset>: the real Caddyfile on a free port
start_caddy() {
    [[ -n ${caddy_pid:-} ]] && { kill "$caddy_pid"; wait "$caddy_pid" 2> /dev/null; }
    port=$(free_port)
    local env=(ECSITE_DOMAIN="http://127.0.0.1:$port" ECSITE_MAINTENANCE_DIR="$mdir" ECSITE_UPSTREAM="127.0.0.1:$app_port"
        XDG_DATA_HOME="$t/data" XDG_CONFIG_HOME="$t/config" CADDY_ADMIN="127.0.0.1:$(free_port)")
    [[ $1 != - ]] && env+=(ECSITE_MAINTENANCE_ALLOW="$1")
    env "${env[@]}" "$caddy" run --config "$src/deploy/caddy/Caddyfile" --adapter caddyfile > "$t/caddy.log" 2>&1 &
    caddy_pid=$!; pids+=("$caddy_pid")
    for _ in $(seq 50); do curl -s -o /dev/null "http://127.0.0.1:$port/" && return; sleep 0.1; done
    echo "caddy did not start:"; cat "$t/caddy.log"; exit 1
}
# req <method> <path> -> "$code" "$body" "$headers"
req() {
    local m=$1 p=$2
    code=$(curl -s -X "$m" ${3:+--data "$3"} -o "$t/body" -D "$t/hdr" -w '%{http_code}' "http://127.0.0.1:$port$p")
    body=$(cat "$t/body"); headers=$(tr -d '\r' < "$t/hdr")
}
is_page() { [[ $code == 503 && $body == *"ただいまメンテナンス中です"* ]] \
    && grep -qx 'Retry-After: 3600' <<< "$headers" && grep -qx 'Cache-Control: no-store' <<< "$headers" \
    && grep -qx 'X-Robots-Tag: noindex, nofollow' <<< "$headers"; }
check() { local name=$1; shift; if "$@"; then pass "$name"; else fail "$name ($code ${body:0:60})"; fi; }
to_app() { [[ $code == 200 && $body == "APP $1 $2" ]]; }

# 1. the configuration is valid as the server would load it
if env ECSITE_DOMAIN=staging.ecsite.example.com "$caddy" validate --config "$src/deploy/caddy/Caddyfile" --adapter caddyfile > "$t/v" 2>&1 \
    && grep -q 'Valid configuration' "$t/v"; then pass validate; else fail validate; cat "$t/v"; fi

# 2. maintenance off: everything reaches the application
start_caddy 192.0.2.1/32
req GET /products;      check off-get to_app GET /products
req POST /cart/add x=1; check off-post to_app POST /cart/add

# 3. maintenance on, 127.0.0.1 not allowed
ECSITE_MAINTENANCE_DIR=$mdir bash "$src/deploy/bin/maintenance.sh" on > "$t/on.out"
check on-message grep -q 'Maintenance is ON' "$t/on.out"
req GET /;                     check on-top is_page
req GET /admin/login;          check on-admin is_page
req GET /products/1?q=a;       check on-product is_page
req POST /login user=a;        check on-post is_page
code=$(curl -s -I -o /dev/null -w '%{http_code}' "http://127.0.0.1:$port/"); [[ $code == 503 ]] && pass on-head || fail "on-head ($code)"
req GET /health;               check on-health to_app GET /health
req POST /webhooks/payjp x=1;  check on-webhook to_app POST /webhooks/payjp
req GET /healthx;              check on-not-health-prefix is_page
req GET /webhooks/payjpx;      check on-not-webhook-prefix is_page

# 4. maintenance on, 127.0.0.1 allowed (one of several addresses): the site as usual
start_caddy "192.0.2.1/32 127.0.0.1/32"
req GET /admin/login;   check allowed-admin to_app GET /admin/login
req POST /login user=a; check allowed-post to_app POST /login

# 4b. caddy.env as the runbook writes it (quoted, two ranges), read by caddy --envfile like systemd would pass it
printf 'ECSITE_DOMAIN=staging.ecsite.example.com\nECSITE_MAINTENANCE_ALLOW="192.0.2.1/32 127.0.0.1/32"\n' > "$t/caddy.env"
if "$caddy" adapt --envfile "$t/caddy.env" --config "$src/deploy/caddy/Caddyfile" --adapter caddyfile 2> /dev/null \
    | grep -qF '"ranges":["192.0.2.1/32","127.0.0.1/32"]'; then pass envfile-quoted-two; else fail envfile-quoted-two; fi

# 5. allow unset: 127.0.0.1/32 is the default, so the server itself passes but nobody else
start_caddy -
req GET /; check unset-default-local to_app GET /

# 5b. allow written but empty ("ECSITE_MAINTENANCE_ALLOW=" in caddy.env): nobody passes, not even the server
start_caddy ""
req GET /; check empty-allows-nobody is_page

# 6. forwarded headers do not make a request allowed
start_caddy 192.0.2.1/32
code=$(curl -s -o "$t/body" -w '%{http_code}' -H 'X-Forwarded-For: 192.0.2.1' -H 'X-Real-IP: 192.0.2.1' "http://127.0.0.1:$port/")
[[ $code == 503 ]] && pass forwarded-ignored || fail "forwarded-ignored ($code)"

# 7. maintenance off again (no reload): the application answers at once
ECSITE_MAINTENANCE_DIR=$mdir bash "$src/deploy/bin/maintenance.sh" off > "$t/off.out"
req GET /products; check off-again to_app GET /products

# 8. application stopped, maintenance off: the same page with 503 (not 502); /health too
kill "$app_pid"; wait "$app_pid" 2> /dev/null
req GET /;          check down-page is_page
req POST /login a=1; check down-post is_page
req GET /health;    [[ $code == 503 ]] && pass down-health-503 || fail "down-health-503 ($code)"
start_app

# 9. maintenance.sh: on twice, off twice, status, refusal without the page
d2=$t/m2; mkdir -p "$d2"
out=$(ECSITE_MAINTENANCE_DIR=$d2 bash "$src/deploy/bin/maintenance.sh" on 2>&1); rc=$?
[[ $rc -ne 0 && $out == *"Missing"*"Nothing was changed"* && ! -e $d2/enabled ]] && pass sh-no-page || fail "sh-no-page ($out)"
cp "$src/deploy/caddy/maintenance.html" "$d2/"
ECSITE_MAINTENANCE_DIR=$d2 bash "$src/deploy/bin/maintenance.sh" on > /dev/null
out=$(ECSITE_MAINTENANCE_DIR=$d2 bash "$src/deploy/bin/maintenance.sh" on)
[[ $out == *"already on"* && $(stat -c %a "$d2/enabled") == 644 ]] && pass sh-on-twice || fail "sh-on-twice ($out)"
out=$(ECSITE_MAINTENANCE_DIR=$d2 bash "$src/deploy/bin/maintenance.sh" status)
[[ $out == "Maintenance: ON"* ]] && pass sh-status-on || fail "sh-status-on ($out)"
ECSITE_MAINTENANCE_DIR=$d2 bash "$src/deploy/bin/maintenance.sh" off > /dev/null
out=$(ECSITE_MAINTENANCE_DIR=$d2 bash "$src/deploy/bin/maintenance.sh" off)
[[ $out == *"already off"* && ! -e $d2/enabled ]] && pass sh-off-twice || fail "sh-off-twice ($out)"
out=$(ECSITE_MAINTENANCE_DIR=$d2 bash "$src/deploy/bin/maintenance.sh" status)
[[ $out == "Maintenance: off"* ]] && pass sh-status-off || fail "sh-status-off ($out)"
out=$(ECSITE_MAINTENANCE_DIR=$d2 bash "$src/deploy/bin/maintenance.sh" restart 2>&1); rc=$?
[[ $rc -eq 2 ]] && pass sh-usage || fail "sh-usage ($rc)"

if (( fails )); then echo "$fails FAILED"; exit 1; fi
echo "ALL PASS"
