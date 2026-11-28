#!/usr/bin/env bash
# Turns a list of test classes into plan lines for scripts/run-isolated-tests.sh, one class per line:
#   tc <class>       run with --testcontainers
#   shared <class>   run with --reset-test-db (the class is @IsolatedTestMode(SHARED) only)
# Input (arguments, or standard input when there are none): test source paths such as grep -rl prints,
# or fully qualified class names. Names that do not end in "Test" (fixtures, mocks, support classes) are
# left out, as the runner refuses them; every name left out is reported on standard error.
# Example: grep -rl 'ShippingStop' src/test/java | scripts/plan-isolated-tests.sh > plan.txt
set -euo pipefail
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
    local annotation
    annotation=$(grep -o '@IsolatedTestMode([^)]*)' "$file" | head -1 || true)
    if [[ $annotation == *SHARED* && $annotation != *TESTCONTAINERS* ]]; then
        echo "shared $class"
    else
        echo "tc $class"
    fi
}

if [[ $# -gt 0 ]]; then
    for item in "$@"; do plan "$item"; done | sort -u
else
    while IFS= read -r item; do plan "$item"; done | sort -u
fi
