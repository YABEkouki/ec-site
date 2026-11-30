#!/usr/bin/env bash
# Turns a list of test classes into plan lines for scripts/run-isolated-tests.sh, one class per line:
#   tc <class>       run with --testcontainers
#   shared <class>   run with --reset-test-db (the class is @IsolatedTestMode(SHARED) only)
# Input (arguments, or standard input when there are none): test source paths such as grep -rl prints,
# or fully qualified class names. Names that do not end in "Test" (fixtures, mocks, support classes) are
# left out, as the runner refuses them; every name left out is reported on standard error.
# Example: grep -rl 'ShippingStop' src/test/java | scripts/plan-isolated-tests.sh > plan.txt
# --batch N (first argument): put up to N classes of the same mode on one line ("tc A B C"), so a runner
# invocation runs them one after another in one database (Feature151). Without it, one class per line.
# A class that pins the schema (spring.flyway.target) needs a database of its own and always gets its own line.
set -euo pipefail
batch=1
if [[ ${1-} == --batch ]]; then
    [[ ${2-} =~ ^[1-9][0-9]*$ ]] || { echo "--batch needs a positive number" >&2; exit 2; }
    batch=$2; shift 2
fi
root=$(cd "$(dirname "$0")/.." && pwd)

plan() {
    local item=$1 class file
    item=${item%$'\r'}
    [[ -z "${item// }" ]] && return 0
    if [[ $item == *.java ]]; then
        file=$item; [[ $file != /* ]] && file=$root/$file
        class=${file#"$root/src/test/java/"}; class=${class%.java}; class=${class//\//.}
    else
        class=$item; file=$root/src/test/java/${class//.//}.java
    fi
    if [[ ! $class =~ ^com\.example\.ecsite(\.[A-Za-z_$][A-Za-z0-9_$]*)+Test$ ]]; then
        echo "left out (not a test class name): $class" >&2; return 0
    fi
    if [[ ! -f $file ]]; then
        echo "left out (no source file): $class" >&2; return 0
    fi
    if ! grep -qE "^[^/*]*\bclass ${class##*.}\b" "$file"; then
        echo "left out (no class of that name, e.g. an annotation): $class" >&2; return 0
    fi
    local annotation
    annotation=$(grep -o '@IsolatedTestMode([^)]*)' "$file" | head -1 || true)
    local alone=""
    grep -q 'flyway\.target' "$file" && alone=" alone"
    if [[ $annotation == *SHARED* && $annotation != *TESTCONTAINERS* ]]; then
        echo "shared $class$alone"
    else
        echo "tc $class$alone"
    fi
}

group() {
    awk -v n="$batch" '
        $3 == "alone" { if (line != "") print line; line = ""; current = ""; print $1 " " $2; next }
        { mode = $1; class = $2
          if (mode != current || count == n) { if (line != "") print line; line = mode; current = mode; count = 0 }
          line = line " " class; count++ }
        END { if (line != "") print line }'
}
if [[ $# -gt 0 ]]; then
    for item in "$@"; do plan "$item"; done | sort -u | group
else
    while IFS= read -r item; do plan "$item"; done | sort -u | group
fi
