#!/usr/bin/env bash
# Feature158-D: builds the application jar of one commit for the AWS staging server (run on the development PC).
# Usage: deploy/bin/build-release.sh [<commit>]   (default HEAD)
# Builds in a temporary git worktree of that commit, so uncommitted changes never enter the jar.
# Tests are not run here: run the full regression on the same commit beforehand.
# Output: ~/ec-site-releases/ec-site-<yyyymmdd>-<12-char commit>.jar and .sha256, plus the newest migration.
set -euo pipefail
repo=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
commit=$(git -C "$repo" rev-parse --verify "${1:-HEAD}^{commit}")
short=${commit:0:12}
name="ec-site-$(date +%Y%m%d)-$short.jar"
outdir=${ECSITE_RELEASE_DIR:-$HOME/ec-site-releases}
mkdir -p "$outdir"
[[ ! -e $outdir/$name ]] || { echo "Already built: $outdir/$name" >&2; exit 1; }
work=$(mktemp -d)
trap 'git -C "$repo" worktree remove --force "$work/src" >/dev/null 2>&1 || true; rm -rf "$work"' EXIT
git -C "$repo" worktree add -q --detach "$work/src" "$commit"
(cd "$work/src" && ./mvnw -q -o -DskipTests -Decsite.release.commit="$commit" package)   # Feature181: commit into build-info
jars=("$work"/src/target/ec-site-*.jar)
[[ ${#jars[@]} -eq 1 && -f ${jars[0]} ]] || { echo "Expected one jar in target/" >&2; exit 1; }
recorded=$(unzip -p "${jars[0]}" BOOT-INF/classes/META-INF/build-info.properties | sed -n 's/^build\.commit=//p')
[[ $recorded == "$commit" ]] || { echo "The jar does not record commit $commit in build-info.properties" >&2; exit 1; }
cp "${jars[0]}" "$outdir/$name"
(cd "$outdir" && sha256sum "$name" > "$name.sha256")
newest=$(ls "$work/src/src/main/resources/db/migration" | sed -n 's/^V\([0-9]*\)__.*/\1/p' | sort -n | tail -1)
echo "Commit:    $commit"
echo "Jar:       $outdir/$name"
echo "SHA-256:   $(cut -d' ' -f1 "$outdir/$name.sha256")"
echo "Migration: newest V$newest"
