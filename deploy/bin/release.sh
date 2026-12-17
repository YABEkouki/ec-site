#!/usr/bin/env bash
# Feature174: releases the EC site to an AWS environment from the development PC, in one command.
#   deploy/bin/release.sh <env> install <commit>   build (if needed), snapshot (if new migrations), upload, switch
#   deploy/bin/release.sh <env> status             which jar runs, the previous one, /health
#   deploy/bin/release.sh <env> rollback           switch back to the previous jar (install-release.sh rollback)
# <env> names the settings file ~/.config/ecsite/release-<env>.conf (deploy/env/release.conf.example).
# The server side is install-release.sh, run as root through SSM Run Command. Nothing is done before "yes".
# Feature175: install also checks that Parameter Store has every name the commit's fetch-env.sh requires (names
# only, read on the instance), places the commit's server scripts in /opt/ecsite/bin, and runs fetch-env.sh.
# Login first: aws sso login --profile <AWS_PROFILE>. docs/operations/aws-staging-release.md.
set -euo pipefail

usage() { echo "Usage: $0 <env> install <commit> | <env> status | <env> rollback" >&2; exit 2; }
[[ $# -ge 2 ]] || usage
env_name=$1 action=$2
[[ $env_name =~ ^[a-z0-9-]+$ ]] || usage

repo=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
conf=${ECSITE_RELEASE_CONF_DIR:-$HOME/.config/ecsite}/release-$env_name.conf
[[ -r $conf ]] || { echo "No settings for '$env_name': $conf (see deploy/env/release.conf.example)" >&2; exit 2; }
# shellcheck disable=SC1090
source "$conf"
for name in AWS_PROFILE AWS_REGION ECSITE_ARTIFACT_BUCKET ECSITE_INSTANCE_NAME ECSITE_DB_INSTANCE \
        ECSITE_SNAPSHOT_PREFIX ECSITE_PUBLIC_URL ECSITE_ENV_PREFIX; do
    [[ -n ${!name:-} ]] || { echo "$name is not set in $conf" >&2; exit 2; }
done
export AWS_PROFILE AWS_REGION
releases=${ECSITE_RELEASE_DIR:-$HOME/ec-site-releases}
remote_dir=/opt/ecsite/bin
remote_bin=$remote_dir/install-release.sh
server_scripts=(fetch-env.sh install-release.sh admin-account.sh maintenance.sh)   # Feature177: maintenance.sh
[[ $ECSITE_ENV_PREFIX =~ ^/[A-Za-z0-9/_.-]+/$ ]] || { echo "ECSITE_ENV_PREFIX must look like /ecsite/stg/env/ ($conf)" >&2; exit 2; }
migrations=src/main/resources/db/migration
command_wait=${ECSITE_COMMAND_WAIT:-600}
poll=${ECSITE_POLL_SECONDS:-5}

say() { printf '%s\n' "$*"; }
fail() { printf '%s\n' "$*" >&2; exit 1; }

confirm() {
    local answer
    read -r -p "Type yes to continue: " answer || true
    [[ $answer == yes ]] || fail "Stopped. Nothing was changed."
}

check_login() {
    aws sts get-caller-identity --query Account --output text > /dev/null 2>&1 \
        || fail "Not logged in to AWS. Run: aws sso login --profile $AWS_PROFILE"
}

instance_id() {
    local ids
    ids=$(aws ec2 describe-instances \
        --filters "Name=tag:Name,Values=$ECSITE_INSTANCE_NAME" "Name=instance-state-name,Values=running" \
        --query 'Reservations[].Instances[].InstanceId' --output text)
    [[ $ids =~ ^i-[0-9a-f]+$ ]] || fail "Expected one running instance named $ECSITE_INSTANCE_NAME, found: '${ids}'"
    printf '%s' "$ids"
}

# Runs a shell command as root on the instance and prints its output. Returns 1 when it did not succeed.
remote() {   # <instance id> <command>
    local iid=$1 cmd=$2 params cid status="" waited=0
    params=$(python3 -I -c 'import json,sys; print(json.dumps({"commands": [sys.argv[1]]}))' "$cmd")
    cid=$(aws ssm send-command --instance-ids "$iid" --document-name AWS-RunShellScript \
        --comment "ec-site release.sh $action" --parameters "$params" \
        --query Command.CommandId --output text)
    while (( waited < command_wait )); do
        sleep "$poll"; waited=$(( waited + poll ))
        status=$(aws ssm get-command-invocation --command-id "$cid" --instance-id "$iid" \
            --query Status --output text 2>/dev/null || echo Pending)
        case $status in Pending | InProgress | Delayed) ;; *) break ;; esac
    done
    aws ssm get-command-invocation --command-id "$cid" --instance-id "$iid" \
        --query StandardOutputContent --output text 2>/dev/null | sed '/^None$/d' || true
    aws ssm get-command-invocation --command-id "$cid" --instance-id "$iid" \
        --query StandardErrorContent --output text 2>/dev/null | sed '/^None$/d' >&2 || true
    [[ $status == Success ]] || { echo "Run Command ended with: ${status:-no answer} (command $cid)" >&2; return 1; }
}

running_jar() {   # <status output> -> jar name of "Running:", or empty
    sed -nE 's/^Running: +(ec-site-[0-9]{8}-[0-9a-f]{12}\.jar)$/\1/p' <<< "$1"
}
previous_jar() {
    sed -nE 's/^Previous: +(ec-site-[0-9]{8}-[0-9a-f]{12}\.jar)$/\1/p' <<< "$1"
}
jar_commit() {   # <jar name> -> full commit (must be in this repository)
    local short=${1%.jar}; short=${short##*-}
    git -C "$repo" rev-parse --verify --quiet "$short^{commit}" \
        || fail "Commit $short of $1 is not in this repository (git fetch?)"
}
new_migrations() {   # <from commit> <to commit> -> migration files added
    git -C "$repo" diff --name-only --diff-filter=A "$1" "$2" -- "$migrations" | sed 's#.*/##' | sort -V
}

# One read-only look at the instance: install-release.sh status, the SHA-256 of the server scripts, and the
# names (never the values) of the parameters under ECSITE_ENV_PREFIX.
look_command() {
    local f
    printf '%s; ' "$remote_bin status"
    for f in "${server_scripts[@]}"; do
        printf 'echo "SCRIPT %s $(sha256sum %s/%s 2>/dev/null | cut -c1-64)"; ' "$f" "$remote_dir" "$f"
    done
    printf 'names=$(aws ssm get-parameters-by-path --region %s --path %s --recursive --query "Parameters[].Name" --output text) || { echo "Could not read the parameter names under %s" >&2; exit 1; }; ' \
        "$AWS_REGION" "$ECSITE_ENV_PREFIX" "$ECSITE_ENV_PREFIX"
    printf 'for n in $names; do echo "PARAM $n"; done'
}
server_sum() {   # <look output> <script> -> SHA-256 on the instance, or empty
    sed -nE "s/^SCRIPT $2 ([0-9a-f]{64})\$/\1/p" <<< "$1"
}
missing_names() {   # <look output> <commit> -> required names that are not in Parameter Store
    local script present
    script=$(git -C "$repo" show "$2:deploy/bin/fetch-env.sh") || fail "No deploy/bin/fetch-env.sh in $2"
    grep -q -- '--print-required' <<< "$script" \
        || fail "fetch-env.sh of this commit cannot list its names (before Feature175). Use the manual runbook."
    present=$(sed -nE "s#^PARAM ${ECSITE_ENV_PREFIX}([A-Z][A-Z0-9_]*)\$#\1#p" <<< "$1" | sort -u)
    bash -s -- --print-required <<< "$script" | sort -u | comm -23 - <(printf '%s\n' "$present")
}

check_health() {
    local body
    body=$(curl -s --max-time 10 "$ECSITE_PUBLIC_URL/health" || true)
    if [[ $body == OK ]]; then say "Health:   OK ($ECSITE_PUBLIC_URL/health)"; else
        say "Health:   NOT OK ($ECSITE_PUBLIC_URL/health answered '${body}')"; return 1; fi
}

after_switch() {   # <instance id>
    say ""; say "== After the switch"
    remote "$1" "$remote_bin status; echo 'WARN/ERROR since the switch:'; journalctl -u ecsite --since '10 min ago' | grep -E ' (WARN|ERROR) ' | tail -n 20 || echo '  (none)'" || true
    check_health
}

do_status() {
    check_login
    local iid; iid=$(instance_id)
    remote "$iid" "$remote_bin status"
    check_health || true
}

do_install() {
    local commit short jar sum iid status_out now_jar now_commit added snapshot
    commit=$(git -C "$repo" rev-parse --verify --quiet "${1}^{commit}") || fail "Not a commit: $1"
    short=${commit:0:12}
    git -C "$repo" fetch --quiet origin main
    git -C "$repo" merge-base --is-ancestor "$commit" origin/main \
        || fail "Commit $short is not in origin/main. Only pushed main commits are released."
    check_login

    jar=$(ls -1t "$releases"/ec-site-*-"$short".jar 2>/dev/null | head -n 1 || true)
    if [[ -z $jar ]]; then
        "$repo/deploy/bin/build-release.sh" "$commit"
        jar=$(ls -1t "$releases"/ec-site-*-"$short".jar | head -n 1)
    fi
    (cd "$releases" && sha256sum --quiet -c "$(basename "$jar").sha256") || fail "SHA-256 of $jar does not match its .sha256"
    sum=$(cut -d' ' -f1 "$jar.sha256")

    iid=$(instance_id)
    status_out=$(remote "$iid" "$(look_command)") || fail "Could not read the running version and the parameter names."
    now_jar=$(running_jar "$status_out")
    added=""
    if [[ -n $now_jar ]]; then
        now_commit=$(jar_commit "$now_jar")
        [[ $now_commit == "$commit" ]] && { say "Already running $now_jar. Nothing to do."; return 0; }
        git -C "$repo" merge-base --is-ancestor "$now_commit" "$commit" \
            || fail "The running $now_jar is not an ancestor of $short. Use rollback or the manual runbook."
        added=$(new_migrations "$now_commit" "$commit")
    else
        added=$(git -C "$repo" ls-tree --name-only "$commit:$migrations" | sort -V | tail -n 1)
        [[ -n $added ]] && added="(first install; newest $added)"
    fi
    snapshot=""
    [[ -n $added ]] && snapshot="$ECSITE_SNAPSHOT_PREFIX-$short"

    local missing required_count f local_sum have changed=() script_line="" stage
    missing=$(missing_names "$status_out" "$commit")
    required_count=$(git -C "$repo" show "$commit:deploy/bin/fetch-env.sh" | bash -s -- --print-required | wc -l)
    if [[ -n $missing ]]; then
        echo "Missing in Parameter Store ($ECSITE_ENV_PREFIX):" >&2; sed 's/^/  /' <<< "$missing" >&2
        fail "Create them first (aws-staging-domain.md chapter 5). Nothing was changed."
    fi
    stage="$releases/scripts-$short"
    mkdir -p "$stage"
    for f in "${server_scripts[@]}"; do
        git -C "$repo" show "$commit:deploy/bin/$f" > "$stage/$f"
        local_sum=$(sha256sum "$stage/$f" | cut -d' ' -f1)
        have=$(server_sum "$status_out" "$f")
        if [[ -z $have ]]; then changed+=("$f"); script_line+="$f (new), "
        elif [[ $have != "$local_sum" ]]; then changed+=("$f"); script_line+="$f (update), "
        else script_line+="$f (same), "; fi
    done

    say "== Release to $env_name"
    say "Commit:     $short $(git -C "$repo" log -1 --format=%s "$commit")"
    say "Jar:        $(basename "$jar")"
    say "SHA-256:    $sum"
    say "Running:    ${now_jar:-none}"
    say "Settings:   $required_count required names in $ECSITE_ENV_PREFIX (all present)"
    say "Scripts:    ${script_line%, }"
    if [[ -n $added ]]; then
        say "Migrations: new"; sed 's/^/  /' <<< "$added"
        say "Snapshot:   $snapshot of $ECSITE_DB_INSTANCE, before the switch"
    else
        say "Migrations: none (no snapshot)"
    fi
    confirm

    if [[ -n $snapshot ]]; then
        if aws rds describe-db-snapshots --db-snapshot-identifier "$snapshot" > /dev/null 2>&1; then
            say "Snapshot $snapshot already exists."
        else
            say "Creating snapshot $snapshot ..."
            aws rds create-db-snapshot --db-instance-identifier "$ECSITE_DB_INSTANCE" \
                --db-snapshot-identifier "$snapshot" --query DBSnapshot.Status --output text > /dev/null
        fi
        aws rds wait db-snapshot-available --db-snapshot-identifier "$snapshot" \
            || fail "Snapshot $snapshot did not become available. Nothing was switched."
        say "Snapshot $snapshot is available."
    fi

    if aws s3api head-object --bucket "$ECSITE_ARTIFACT_BUCKET" --key "releases/$(basename "$jar")" > /dev/null 2>&1; then
        say "Already in S3: releases/$(basename "$jar")"
    else
        aws s3 cp --only-show-errors "$jar" "s3://$ECSITE_ARTIFACT_BUCKET/releases/$(basename "$jar")"
        say "Uploaded to S3: releases/$(basename "$jar")"
    fi

    local place=""
    for f in "${changed[@]}"; do
        local_sum=$(sha256sum "$stage/$f" | cut -d' ' -f1)
        aws s3 cp --only-show-errors "$stage/$f" "s3://$ECSITE_ARTIFACT_BUCKET/releases/scripts/$short/$f"
        place+="aws s3 cp --only-show-errors s3://$ECSITE_ARTIFACT_BUCKET/releases/scripts/$short/$f \$d/$f && "
        place+="echo '$local_sum  '\$d/$f | sha256sum -c --quiet && install -m 755 -o root -g root \$d/$f $remote_dir/$f && "
        place+="echo 'Placed $remote_dir/$f' && "
    done
    (( ${#changed[@]} )) && say "Uploaded to S3: releases/scripts/$short/ (${changed[*]})"
    say ""; say "== Scripts and environment file on $ECSITE_INSTANCE_NAME"
    if ! remote "$iid" "d=\$(mktemp -d) && trap 'rm -rf \$d' EXIT && ${place}$remote_dir/fetch-env.sh $ECSITE_ENV_PREFIX"; then
        fail "Placing the scripts or writing the environment file did not finish. The jar was not switched."
    fi

    say ""; say "== Switching on $ECSITE_INSTANCE_NAME (up to a few minutes)"
    if ! remote "$iid" "$remote_bin install $(basename "$jar") $sum"; then
        echo "The switch did not finish. To go back: $0 $env_name rollback" >&2
        exit 1
    fi
    after_switch "$iid"
}

do_rollback() {
    local iid status_out now_jar prev_jar added=""
    check_login
    iid=$(instance_id)
    status_out=$(remote "$iid" "$remote_bin status") || fail "Could not read the running version."
    now_jar=$(running_jar "$status_out"); prev_jar=$(previous_jar "$status_out")
    [[ -n $now_jar && -n $prev_jar ]] || fail "Nothing to go back to (Running: ${now_jar:-none}, Previous: ${prev_jar:-none})."
    say "== Rollback on $env_name"
    say "Running:  $now_jar"
    say "Back to:  $prev_jar"
    local now_commit prev_commit
    now_commit=$(jar_commit "$now_jar"); prev_commit=$(jar_commit "$prev_jar")
    if git -C "$repo" merge-base --is-ancestor "$prev_commit" "$now_commit"; then
        added=$(new_migrations "$prev_commit" "$now_commit")
    fi
    if [[ -n $added ]]; then
        say "Migrations added since $prev_jar (the database keeps them):"; sed 's/^/  /' <<< "$added"
        say "Check aws-staging-release.md chapter 4 before going on: the previous jar must work on this database."
    else
        say "Migrations: none between the two jars."
    fi
    confirm
    remote "$iid" "$remote_bin rollback" || fail "The rollback did not finish. See journalctl on the instance."
    after_switch "$iid"
}

case $action in
install) [[ $# -eq 3 ]] || usage; do_install "$3" ;;
status) [[ $# -eq 2 ]] || usage; do_status ;;
rollback) [[ $# -eq 2 ]] || usage; do_rollback ;;
*) usage ;;
esac
