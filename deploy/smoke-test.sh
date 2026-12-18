#!/usr/bin/env bash
# Starts the image with Compose on SQLite, then on PostgreSQL, and checks that it becomes ready,
# survives a restart and goes unready (503) while PostgreSQL is down. CI runs it after building
# the image; it catches what the tests cannot, such as a JDK module missing from the jlink
# runtime or a container setting that breaks the SQLite driver.
#
#   deploy/smoke-test.sh          (uses port 8080 on localhost; removes its volumes afterwards)
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

ready() {
  for _ in $(seq 1 120); do
    if [[ "$(curl -s -o /dev/null -w '%{http_code}' localhost:8080/readyz)" == "$1" ]]; then return 0; fi
    sleep 0.5
  done
  echo "readyz did not answer $1" >&2
  return 1
}

run() {
  local name="$1"; shift
  echo "== $name"
  trap 'docker compose '"$*"' logs server | tail -40; docker compose '"$*"' down -v' EXIT
  docker compose "$@" up -d --build --quiet-pull
  ready 200
  docker compose "$@" restart server
  ready 200
  if docker compose "$@" config --services | grep -qx postgres; then
    docker compose "$@" stop postgres
    ready 503
    docker compose "$@" start postgres
    ready 200
  fi
  if docker compose "$@" logs server | grep -q '"level":"ERROR"'; then
    echo "The server logged errors" >&2
    return 1
  fi
  docker compose "$@" down -v
  trap - EXIT
  echo "ok"
}

run sqlite -f compose.yaml
run postgresql -f compose.yaml -f compose.postgres.yaml
