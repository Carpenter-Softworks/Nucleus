#!/usr/bin/env bash
# Removes the nucleus-check stack that up.sh started: its containers, networks and volumes, and the two
# images that compose built for it. What is under work/ stays.
# Usage: deploy/checks/down.sh
set -euo pipefail
unset CDPATH COMPOSE_FILE COMPOSE_PROJECT_NAME COMPOSE_ENV_FILES COMPOSE_DISABLE_ENV_FILE
W=$(cd "$(dirname "$0")" && pwd)/work
run() { printf '+' >&2; printf ' %q' "$@" >&2; echo >&2; "$@"; }
dc() { run docker compose -p nucleus-check "$@"; }

if [[ -d $W && -n $(docker compose -p nucleus-check ps -aq) ]]; then
  # What the services printed goes with their containers. up.sh wrote the mode if it came to its end.
  docker compose -p nucleus-check logs >"$W/services-$(cat "$W/mode" 2>/dev/null || echo unfinished).log" 2>&1 ||
    true
fi
rm -f "$W/mode"
# By the project's name alone, so that it also works once work/ is gone.
dc down -v --remove-orphans --rmi local
dc ls -a --filter name=nucleus-check
