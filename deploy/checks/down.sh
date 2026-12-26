#!/usr/bin/env bash
# Removes the nucleus-check stack that up.sh started, its upstream container included, with its volumes.
# Usage: deploy/checks/down.sh
set -euo pipefail
R=$(cd "$(dirname "$0")" && pwd)
W=$R/work
run() { printf '+' >&2; printf ' %q' "$@" >&2; echo >&2; "$@"; }
unset COMPOSE_FILE COMPOSE_PROJECT_NAME

if [[ -f $W/root/deploy/compose.yaml ]]; then
  cd "$W/root/deploy"
  # Keep what the upstream printed, since "down" removes its container and log.
  docker compose -p nucleus-check logs upstream >"$W/upstream.out" 2>&1 || true
  run docker compose -p nucleus-check down -v --remove-orphans
fi

run docker compose ls -a
run ss -ltnH 'sport = :443'
