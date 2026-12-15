#!/usr/bin/env bash
# Feature158-D: switches the EC site on the AWS staging server to another jar, or back to the previous one.
#   sudo install-release.sh install <jar name> <sha256>   download from S3, check, switch, restart, wait
#   sudo install-release.sh rollback                      switch back to the jar used before the last switch
#   sudo install-release.sh status                        which jar runs now, and which is the previous one
# The bucket comes from ECSITE_ARTIFACT_BUCKET (for example in /etc/ecsite/release.conf, read below).
# It never touches the database: migrations run when the application starts, and are never undone here.
set -euo pipefail
home=${ECSITE_HOME:-/opt/ecsite}
releases=$home/releases
current=$home/ec-site.jar
previous=$releases/previous
conf=${ECSITE_RELEASE_CONF:-/etc/ecsite/release.conf}
[[ -r $conf ]] && source "$conf"
health_url=${ECSITE_HEALTH_URL:-http://127.0.0.1:8080/login}
wait_seconds=${ECSITE_START_WAIT:-240}

running() { readlink -f "$current" 2>/dev/null || true; }

switch_to() {   # <jar path>
    local target=$1 now
    now=$(running)
    # Feature169: on the first install there is no jar yet (readlink -f still prints the path), so nothing to go back to.
    if [[ -n $now && -f $now && $now != "$target" ]]; then
        echo "$now" > "$previous.tmp" && mv "$previous.tmp" "$previous"
    fi
    ln -sfn "$target" "$current.tmp" && mv -T "$current.tmp" "$current"
    echo "Restarting with $(basename "$target") ..."
    systemctl restart ecsite
    for ((i = 0; i < wait_seconds; i += 5)); do
        sleep 5
        if [[ $(curl -s -o /dev/null -w '%{http_code}' "$health_url" || true) == 200 ]]; then
            echo "Started: $(basename "$target") answers on $health_url."
            return 0
        fi
        systemctl is-failed --quiet ecsite && break
    done
    echo "Not started within ${wait_seconds}s. See: journalctl -u ecsite --since '10 min ago'" >&2
    [[ -s $previous ]] && echo "To go back to $(basename "$(cat "$previous")"): $0 rollback" >&2
    return 1
}

case "${1:-}" in
install)
    [[ $# -eq 3 ]] || { echo "Usage: $0 install <jar name> <sha256>" >&2; exit 2; }
    name=$2 sum=$3
    [[ $name =~ ^ec-site-[0-9]{8}-[0-9a-f]{12}\.jar$ ]] || { echo "Not a release jar name: $name" >&2; exit 2; }
    [[ $sum =~ ^[0-9a-f]{64}$ ]] || { echo "Not a SHA-256: $sum" >&2; exit 2; }
    [[ -n ${ECSITE_ARTIFACT_BUCKET:-} ]] || { echo "ECSITE_ARTIFACT_BUCKET is not set ($conf)" >&2; exit 2; }
    mkdir -p "$releases"
    target=$releases/$name
    if [[ ! -f $target ]]; then
        aws s3 cp --only-show-errors "s3://$ECSITE_ARTIFACT_BUCKET/releases/$name" "$target.part"
        mv "$target.part" "$target"
    fi
    if [[ $(sha256sum "$target" | cut -d' ' -f1) != "$sum" ]]; then
        rm -f "$target"
        echo "SHA-256 does not match. Removed the download; nothing was switched." >&2
        exit 1
    fi
    chmod 644 "$target"
    [[ $(running) == "$target" ]] && { echo "Already running $name. Nothing was switched."; exit 0; }
    switch_to "$target"
    ;;
rollback)
    [[ $# -eq 1 ]] || { echo "Usage: $0 rollback" >&2; exit 2; }
    [[ -s $previous ]] || { echo "No previous jar is recorded." >&2; exit 1; }
    target=$(cat "$previous")
    [[ -f $target ]] || { echo "The previous jar is missing: $target" >&2; exit 1; }
    # Feature169: a record written by the first install of older versions of this script points at the link itself.
    [[ $target == "$releases"/* ]] || { echo "Not a jar in $releases: $target (remove $previous)" >&2; exit 1; }
    switch_to "$target"
    ;;
status)
    echo "Running:  $(basename "$(running)")"
    echo "Previous: $([[ -s $previous ]] && basename "$(cat "$previous")" || echo none)"
    ;;
*)
    echo "Usage: $0 install <jar name> <sha256> | rollback | status" >&2; exit 2 ;;
esac
