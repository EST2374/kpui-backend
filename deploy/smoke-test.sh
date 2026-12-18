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

# Registers the first account with the setup token from the log, then reads it with the access
# token: Argon2id, the database and the token lookup in the real image.
first_account() {
  local setup body access
  setup="$(docker compose "$@" logs --no-log-prefix server | grep -oE '^  [A-Za-z0-9_-]{43}$' | tail -1 | tr -d ' ')"
  [[ -n "$setup" ]] || { echo "no setup token in the log" >&2; return 1; }
  body="$(curl -sf -H 'Content-Type: application/json' localhost:8080/api/v1/auth/register \
    -d '{"invite_token":"'"$setup"'","username":"admin","display_name":"Admin","password":"smoke-test-password","device":{"name":"Smoke test","platform":"linux"}}')" \
    || { echo "registering with the setup token failed" >&2; return 1; }
  access="$(sed -E 's/.*"access_token":"([^"]+)".*/\1/' <<<"$body")"
  curl -sf -o /dev/null -H "Authorization: Bearer $access" localhost:8080/api/v1/account \
    || { echo "the new account cannot be read" >&2; return 1; }
}

run() {
  local name="$1"; shift
  echo "== $name"
  trap 'docker compose '"$*"' logs server | tail -40; docker compose '"$*"' down -v' EXIT
  docker compose "$@" up -d --build --quiet-pull
  ready 200
  docker compose "$@" restart server
  ready 200
  first_account "$@"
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
