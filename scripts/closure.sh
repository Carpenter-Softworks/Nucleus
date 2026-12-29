#!/usr/bin/env bash
# Checks the SHA-256 of every released artifact that Maven resolves (ADR-14): against devkit's list and
# against .mvn/checksums.sha256, which holds what devkit's lacks. The resolver skips snapshots, which the
# project's own modules need, so a snapshot dependency would pass. Usage: scripts/closure.sh <verify|args|record>
# verify: builds the application and its dependency graph, and fails on an artifact that is in neither list
#   or differs. First it proves that the check still refuses an unlisted artifact. With REVISION it then
#   builds both anew with that version.
# args: prints the arguments that make another Maven run do the same, for the dependency-graph workflow.
#   The joined list stays in RUNNER_TEMP.
# record: writes .mvn/checksums.sha256 anew from what Maven Central serves now. A path that has another hash
#   than listed stops it.
# verify and record run Maven through devkit's mvn_checked.sh, with this script's keys after its own. make
# has to start them, since they need its JAVA_VERSION.
set -euo pipefail
mode=${1:-}
[[ $mode == verify || $mode == args || $mode == record ]] || { echo "usage: $0 <verify|args|record>" >&2; exit 2; }
unset CDPATH MAVEN_ARGS
export MAVEN_SKIP_RC=1 # a mavenrc could set MAVEN_ARGS again
cd "$(dirname "$0")/.."
DEVKIT=$(./devkitw path)
export DEVKIT PROJECT_ROOT=$PWD
# shellcheck source=/dev/null
. "$DEVKIT/scripts/lib/get_maven.sh"

devkit_list=$DEVKIT/java/checksums/checksums.sha256
project_list=.mvn/checksums.sha256
# The graph plugin's goal and version are what the action in dependency-graph.yml runs. Its README names
# only the version, its src/snapshot-generator.ts both: move them together.
goals=(clean package -DskipTests -Dmaven.test.skip=false
  com.github.ferstl:depgraph-maven-plugin:4.0.3:graph -DgraphFormat=json)

# set_keys DIR FAIL: sets keys to the arguments that make Maven's resolver check against
# DIR/checksums.sha256, and fail on an unlisted artifact if FAIL is true
set_keys() {
  local source=-Daether.trustedChecksumsSource.summaryFile
  local check=-Daether.artifactResolver.postProcessor.trustedChecksums
  keys=("$source=true" "$source.basedir=$1" "$source.originAware=false" "$check=true"
    "$check.checksumAlgorithms=SHA-256" "$check.scope=all" "$check.failIfMissing=$2" "$check.record=false")
}
# The project's list goes first: of two hashes for a path the last wins, so it cannot override devkit's.
join_lists() { mkdir -p "$1" && cat "$project_list" "$devkit_list" >"$1/checksums.sha256"; }

if [[ $mode == args ]]; then
  dir=${RUNNER_TEMP:?}/closure
  join_lists "$dir"
  set_keys "$dir" true
  echo "${keys[*]}"
  exit
fi

tmp=$(mktemp -d)
trap 'rm -rf -- "${tmp:?}"' EXIT
join_lists "$tmp/joined"
launcher=$MVN_LAUNCHER
export MVN_LAUNCHER=$tmp/mvn
# build ARG...: runs the goals through devkit's wrapper, which runs MVN_LAUNCHER: here a shim that puts
# keys last on Maven's command line, where they win
build() {
  printf '#!/usr/bin/env bash\nexec %q "$@"%s\n' "$launcher" "$(printf ' %q' "${keys[@]}")" >"$MVN_LAUNCHER"
  chmod +x "$MVN_LAUNCHER"
  "$MVN_CMD" -B -ntp -q "$@" "${goals[@]}"
}

if [[ $mode == verify ]]; then
  mkdir "$tmp/empty"
  : >"$tmp/empty/checksums.sha256"
  set_keys "$tmp/empty" true
  if output=$(build 2>&1) || [[ $output != *'Missing from summaryFile trusted checksum(s)'* ]]; then
    echo "ERROR: Maven did not end by refusing an unlisted artifact, as it has to. The output ends:" >&2
    tail -n 20 <<<"$output" >&2
    exit 1
  fi
  set_keys "$tmp/joined" true
  build
  # Maven checks the project's own modules too unless their version is a snapshot, and no list can have
  # them. So the build above refuses every artifact that is not listed, and this one, which is offline,
  # gets no other: it lets a missing entry pass, but not a wrong checksum.
  if [[ -n ${REVISION:-} ]]; then
    set_keys "$tmp/joined" false
    build -o "-Drevision=$REVISION"
  fi
  echo "Built the application from listed artifacts only."
  exit
fi

# Nothing but Maven Central: an empty local repository, no settings of this machine, and every repository
# mirrored to Central.
echo '<settings/>' >"$tmp/settings.xml"
echo '<settings><mirrors><mirror><id>central</id><mirrorOf>*</mirrorOf>' \
  '<url>https://repo.maven.apache.org/maven2</url></mirror></mirrors></settings>' >"$tmp/global-settings.xml"
central=(-s "$tmp/settings.xml" -gs "$tmp/global-settings.xml" --strict-checksums
  -Dmaven.repo.local="$tmp/repository")
# Fetch everything with the lists on, so that a listed path with another hash is refused before it runs.
set_keys "$tmp/joined" false
if ! build "${central[@]}" >"$tmp/log" 2>&1; then
  cat "$tmp/log" >&2
  if grep -q 'Checksum validation failed.*Trusted Checksums Source: summaryFile' "$tmp/log"; then
    echo "A listed path with another hash is an alarm. Only if the change is real and understood, delete its" \
      "line from $project_list and record again. A path of devkit's list needs a new devkit." >&2
  fi
  exit 1
fi
# Then record what that build resolved. A directory of its own: the resolver merges into an existing file.
mkdir "$tmp/recording"
set_keys "$tmp/recording" false
keys+=(-Daether.artifactResolver.postProcessor.trustedChecksums.record=true)
build "${central[@]}" -o
[[ -s $tmp/recording/checksums.sha256 ]] ||
  { echo "ERROR: nothing was recorded; the resolver's keys did not take effect." >&2; exit 1; }
awk 'FILENAME == ARGV[1] { listed[$2]; next } !($2 in listed)' "$devkit_list" "$tmp/recording/checksums.sha256" |
  LC_ALL=C sort -k2 >"$tmp/new"
cp "$tmp/new" "$project_list"
echo "Recorded $(wc -l <"$project_list") artifacts in $project_list. Read the diff."
