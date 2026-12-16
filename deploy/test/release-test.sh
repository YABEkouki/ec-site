#!/usr/bin/env bash
# Feature174: tries deploy/bin/release.sh against a fake aws and curl, in a throwaway git repository.
# Nothing reaches AWS. Usage: deploy/test/release-test.sh   (prints PASS/FAIL per case; exit 1 on any FAIL)
set -uo pipefail
src=$(cd "$(dirname "$0")/../.." && pwd)
t=$(mktemp -d); trap 'rm -rf "$t"' EXIT
stub=$t/stub; mkdir -p "$stub/s3" "$t/bin" "$t/conf" "$t/releases"
fails=0

# ---- fake aws: state in $stub (running, previous, snapshots, objects), every call in $stub/calls
cat > "$t/bin/aws" <<'AWS'
#!/usr/bin/env bash
s=$STUB; echo "$*" >> "$s/calls"
arg() { local want=$1; shift; while [[ $# -gt 0 ]]; do [[ $1 == "$want" ]] && { echo "$2"; return; }; shift; done; }
case "$1 $2" in
"sts get-caller-identity") [[ -e $s/loggedout ]] && { echo "token expired" >&2; exit 255; }; echo 123456789012 ;;
"ec2 describe-instances") echo i-0123456789abcdef0 ;;
"ssm send-command")
    cmd=$(python3 -I -c 'import json,sys; print(json.loads(sys.argv[1])["commands"][0])' "$(arg --parameters "$@")")
    cid=c$RANDOM$RANDOM; out=""; st=Success
    run=$(cat "$s/running" 2>/dev/null); prev=$(cat "$s/previous" 2>/dev/null)
    case $cmd in
    *"install-release.sh install "*)
        jar=$(awk '{print $3}' <<< "$cmd")
        if [[ -e $s/failinstall ]]; then out="Not started within 240s."; st=Failed
        else [[ -n $run ]] && echo "$run" > "$s/previous"; echo "$jar" > "$s/running"; out="Started: $jar answers."; fi ;;
    *"install-release.sh rollback"*)
        echo "$prev" > "$s/running"; echo "$run" > "$s/previous"; out="Started: $prev answers." ;;
    esac
    if [[ $cmd == *"install-release.sh status"* ]]; then
        out+=$'\n'"Running:  $(cat "$s/running" 2>/dev/null || echo none)"$'\n'"Previous: $(cat "$s/previous" 2>/dev/null || echo none)"
    fi
    printf '%s' "$out" > "$s/out.$cid"; echo "$st" > "$s/status.$cid"; echo "$cid" ;;
"ssm get-command-invocation")
    cid=$(arg --command-id "$@")
    case $(arg --query "$@") in
    Status) cat "$s/status.$cid" ;;
    StandardOutputContent) cat "$s/out.$cid"; echo ;;
    StandardErrorContent) echo ;;
    esac ;;
"rds describe-db-snapshots") [[ -e $s/snap.$(arg --db-snapshot-identifier "$@") ]] || exit 254 ;;
"rds create-db-snapshot") touch "$s/snap.$(arg --db-snapshot-identifier "$@")"; echo creating ;;
"rds wait") exit 0 ;;
"s3api head-object") [[ -e $s/s3/$(basename "$(arg --key "$@")") ]] || exit 254 ;;
"s3 cp") touch "$s/s3/$(basename "$4")" ;;
*) echo "fake aws: unexpected $*" >&2; exit 99 ;;
esac
AWS
printf '#!/usr/bin/env bash\necho OK\n' > "$t/bin/curl"
chmod +x "$t/bin/aws" "$t/bin/curl"

# ---- throwaway repository with a pushed main: c1 (V1), c2 (no migration), c3 (V2); c4 not pushed
git init -q --bare "$t/origin.git"
git clone -q "$t/origin.git" "$t/repo" 2>/dev/null
cd "$t/repo" || exit 1
git config user.email test@example.com; git config user.name test
git checkout -q -b main
mkdir -p deploy/bin src/main/resources/db/migration
cp "$src/deploy/bin/release.sh" deploy/bin/
cat > deploy/bin/build-release.sh <<'BUILD'
#!/usr/bin/env bash
c=$(git rev-parse "$1"); n="ec-site-20261216-${c:0:12}.jar"
echo "jar of $c" > "$ECSITE_RELEASE_DIR/$n"; (cd "$ECSITE_RELEASE_DIR" && sha256sum "$n" > "$n.sha256")
BUILD
chmod +x deploy/bin/*.sh
echo "select 1;" > src/main/resources/db/migration/V1__one.sql
git add -A; git commit -q -m c1; c1=$(git rev-parse HEAD)
echo x > note.txt; git add -A; git commit -q -m c2; c2=$(git rev-parse HEAD)
echo "select 2;" > src/main/resources/db/migration/V2__two.sql
git add -A; git commit -q -m c3; c3=$(git rev-parse HEAD)
git push -q origin main 2>/dev/null
echo y > other.txt; git add -A; git commit -q -m c4; c4=$(git rev-parse HEAD)

cat > "$t/conf/release-staging.conf" <<'CONF'
AWS_PROFILE=test
AWS_REGION=ap-northeast-1
ECSITE_ARTIFACT_BUCKET=bucket
ECSITE_INSTANCE_NAME=ecsite-stg-app
ECSITE_DB_INSTANCE=ecsite-stg-db
ECSITE_SNAPSHOT_PREFIX=ecsite-stg-before
ECSITE_PUBLIC_URL=https://staging.example.test
CONF
export STUB=$stub PATH="$t/bin:$PATH" ECSITE_RELEASE_CONF_DIR=$t/conf ECSITE_RELEASE_DIR=$t/releases ECSITE_POLL_SECONDS=0

rel() { local answer=$1; shift; printf '%s\n' "$answer" | deploy/bin/release.sh staging "$@" > "$t/out" 2>&1; echo $? > "$t/rc"; }
check() {   # <case> <expected rc> <grep pattern in output> [<file that must exist>|!<file that must not exist>]
    local rc; rc=$(cat "$t/rc")
    local ok=true
    [[ $rc == "$2" ]] || ok=false
    grep -qE "$3" "$t/out" || ok=false
    if [[ -n ${4:-} ]]; then
        if [[ $4 == !* ]]; then [[ ! -e ${4#!} ]] || ok=false; else [[ -e $4 ]] || ok=false; fi
    fi
    [[ -n ${SHOW:-} ]] && sed "s/^/      /" "$t/out"
    if $ok; then echo "PASS  $1"; else echo "FAIL  $1 (rc=$rc)"; sed 's/^/      /' "$t/out"; fails=$((fails + 1)); fi
}
s1=${c1:0:12} s2=${c2:0:12} s3=${c3:0:12}

touch "$stub/loggedout"; rel yes install "$c1"
check "not logged in: stops before anything" 1 "aws sso login --profile test" "!$stub/running"
rm "$stub/loggedout"

rel yes install "$c4"
check "unpushed commit is refused" 1 "is not in origin/main"

rel no install "$c1"
check "answer other than yes changes nothing" 1 "Nothing was changed" "!$stub/snap.ecsite-stg-before-$s1"
[[ ! -e $stub/running && ! -e $stub/s3/ec-site-20261216-$s1.jar ]] || { echo "FAIL  ... nothing uploaded or switched"; fails=$((fails + 1)); }

rel yes install "$c1"
check "first install: snapshot, upload, switch" 0 "Health: +OK" "$stub/snap.ecsite-stg-before-$s1"
grep -q "Running:  ec-site-20261216-$s1.jar" "$t/out" || { echo "FAIL  ... status after first install"; fails=$((fails + 1)); }

rel yes install "$c2"
check "no new migration: no snapshot" 0 "Migrations: none" "!$stub/snap.ecsite-stg-before-$s2"

rel yes install "$c2"
check "same version: nothing to do" 0 "Already running ec-site-20261216-$s2.jar"

rel yes install "$c3"
check "new migration V2: snapshot first" 0 "V2__two.sql" "$stub/snap.ecsite-stg-before-$s3"

rel yes rollback
check "rollback shows the kept migration and goes back" 0 "V2__two.sql"
[[ $(cat "$stub/running") == "ec-site-20261216-$s2.jar" ]] || { echo "FAIL  ... rollback target"; fails=$((fails + 1)); }

rel yes install "$c1"
check "older commit than the running one is refused" 1 "is not an ancestor"

rel yes install "$c3"
touch "$stub/failinstall"; echo "ec-site-20261216-$s2.jar" > "$stub/running"
rel yes install "$c3"
check "failed switch: shows the rollback command" 1 "release.sh staging rollback"
rm "$stub/failinstall"

rel yes status
check "status" 0 "Previous: "

calls=$(wc -l < "$stub/calls")
grep -qE "delete|terminate|stop-" "$stub/calls" && { echo "FAIL  a destructive call was made"; fails=$((fails + 1)); }
echo "($calls aws calls, $fails failed)"
(( fails == 0 ))
