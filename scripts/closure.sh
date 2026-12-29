#!/usr/bin/env bash
# Checks the SHA-256 of every artifact that Maven resolves (ADR-14): against devkit's list and against
# .mvn/checksums.sha256, which holds what devkit's lacks. Usage: scripts/closure.sh <verify|args|record>
# verify: builds the application, and fails on an artifact that is in neither list or differs.
# args: prints the arguments that make another Maven run do the same, for the dependency-graph workflow.
#   The joined list stays in RUNNER_TEMP.
# record: writes .mvn/checksums.sha256 anew from what Maven Central serves now.
# Maven runs without devkit's mvn_checked.sh, which lets an artifact that is in no list pass.
set -euo pipefail
mode=${1:-}
[[ $mode == verify || $mode == args || $mode == record ]] || { echo "usage: $0 <verify|args|record>" >&2; exit 2; }
unset CDPATH
cd "$(dirname "$0")/.."
DEVKIT=$(./devkitw path)
export DEVKIT PROJECT_ROOT=$PWD
# shellcheck source=/dev/null
. "$DEVKIT/scripts/lib/get_maven.sh"

devkit_list=$DEVKIT/java/checksums/checksums.sha256
project_list=.mvn/checksums.sha256
# The version that the action in dependency-graph.yml runs, which its README names: move both together.
graph=(com.github.ferstl:depgraph-maven-plugin:4.0.3:aggregate -DgraphFormat=json)
build=(clean package -DskipTests)

# keys DIR: sets keys to the arguments that make Maven's resolver check against DIR/checksums.sha256
keys() {
  local source=-Daether.trustedChecksumsSource.summaryFile check=-Daether.artifactResolver.postProcessor.trustedChecksums
  keys=("$source=true" "$source.basedir=$1" "$source.originAware=false"
    "$check=true" "$check.checksumAlgorithms=SHA-256" "$check.scope=all" "$check.failIfMissing=true")
}
join_lists() { cat "$project_list" "$devkit_list" >"$1/checksums.sha256"; }

if [[ $mode == args ]]; then
  dir=${RUNNER_TEMP:?}/closure
  mkdir -p "$dir"
  join_lists "$dir"
  keys "$dir"
  echo "${keys[*]}"
  exit
fi

tmp=$(mktemp -d)
trap 'rm -rf -- "${tmp:?}"' EXIT
keys "$tmp"
if [[ $mode == verify ]]; then
  join_lists "$tmp"
  "$MVN_LAUNCHER" -B -ntp -q "${build[@]}" "${keys[@]}"
  echo "Built the application from listed artifacts only."
  exit
fi

# Nothing but Maven Central: an empty repository, and no mirror of this machine's settings.
echo '<settings/>' >"$tmp/settings.xml"
record() {
  "$MVN_LAUNCHER" -B -ntp -q -s "$tmp/settings.xml" -gs "$tmp/settings.xml" -Dmaven.repo.local="$tmp/repository" \
    "$@" "${keys[@]}" -Daether.artifactResolver.postProcessor.trustedChecksums.record=true
}
record "${build[@]}"
record "${graph[@]}"
touch "$project_list"
# A path that has another hash than before is an alarm: what Maven Central released never changes.
awk '{ if (NR != FNR && $2 in hash && hash[$2] != $1) { print "ERROR: another hash than recorded: " $2; bad = 1 } }
  FILENAME != ARGV[ARGC - 1] { hash[$2] = $1 } END { exit bad }' \
  "$devkit_list" "$project_list" "$tmp/checksums.sha256" >&2
awk 'NR == FNR { listed[$2]; next } !($2 in listed)' "$devkit_list" "$tmp/checksums.sha256" |
  LC_ALL=C sort -k2 >"$tmp/new"
cp "$tmp/new" "$project_list"
echo "Recorded $(wc -l <"$project_list") artifacts in $project_list. Read the diff."
