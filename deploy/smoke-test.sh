#!/usr/bin/env bash
# Starts the image with Compose on SQLite, on PostgreSQL and with blobs in S3 (SeaweedFS), and
# checks that it becomes ready, survives a restart, stores and reads a blob, backs up and
# restores, and goes unready (503) while PostgreSQL or S3 is down. CI runs it after building
# the image; it catches what the tests cannot, such as a JDK module missing from the jlink
# runtime or a container setting that breaks the SQLite driver.
#
#   deploy/smoke-test.sh          (uses port 8080 on localhost; removes its volumes afterwards)
#
# KPUI_SMOKE_BUILD=0 starts an image built before (kpui-backend:dev) instead of building it.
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
  local body
  local setup
  setup="$(docker compose "$@" logs --no-log-prefix server | grep -oE '^  [A-Za-z0-9_-]{43}$' | tail -1 | tr -d ' ')"
  [[ -n "$setup" ]] || { echo "no setup token in the log" >&2; return 1; }
  body="$(curl -sf -H 'Content-Type: application/json' localhost:8080/api/v1/auth/register \
    -d '{"invite_token":"'"$setup"'","username":"admin","display_name":"Admin","password":"smoke-test-password","device":{"name":"Smoke test","platform":"linux"}}')" \
    || { echo "registering with the setup token failed" >&2; return 1; }
  access="$(sed -E 's/.*"access_token":"([^"]+)".*/\1/' <<<"$body")"
  space="$(sed -E 's/.*"personal_space_id":"([^"]+)".*/\1/' <<<"$body")"
  curl -sf -o /dev/null -H "Authorization: Bearer $access" localhost:8080/api/v1/account \
    || { echo "the new account cannot be read" >&2; return 1; }
}

# Pushes a note titled $1 with the account of first_account.
note() {
  curl -sf -o /dev/null -H "Authorization: Bearer $access" -H 'Content-Type: application/json' localhost:8080/api/v1/sync/push \
    -d '{"mutations":[{"mutation_id":"'"$(uuid)"'","space_id":"'"$space"'","collection":"notes","id":"'"$(uuid)"'","op":"put","payload":{"title":"'"$1"'","body":""}}]}'
}

uuid() { cat /proc/sys/kernel/random/uuid; }

# Uploads the text $1 as a blob into the account's space in one chunk.
blob() {
  local hash id
  hash="$(printf '%s' "$1" | sha256sum | cut -d' ' -f1)"
  id="$(curl -sf -H "Authorization: Bearer $access" -H 'Content-Type: application/json' "localhost:8080/api/v1/spaces/$space/uploads" \
    -d '{"sha256":"'"$hash"'","size":'"${#1}"'}' | sed -E 's/.*"id":"([^"]+)".*/\1/')"
  curl -sf -X PATCH -H "Authorization: Bearer $access" -H 'Upload-Offset: 0' -H 'Content-Type: application/offset+octet-stream' \
    --data-binary "$1" "localhost:8080/api/v1/uploads/$id" | grep -q '"complete":true' \
    || { echo "uploading a blob failed" >&2; return 1; }
}

# Prints the blob whose bytes are the text $1, or fails if the server does not have it.
fetch() {
  curl -sf -H "Authorization: Bearer $access" \
    "localhost:8080/api/v1/spaces/$space/blobs/$(printf '%s' "$1" | sha256sum | cut -d' ' -f1)"
}

# The server's VAPID key for push (B10), made at its first start: elliptic curves in the image.
vapid_key() {
  curl -sf -H "Authorization: Bearer $access" localhost:8080/api/v1/push/config | sed -E 's/.*"vapid_public_key":"([^"]+)".*/\1/'
}

# Backs up, changes something, restores: the change is gone, a device's old sync token gets a
# full resync because the restore renewed the epoch, and the push key is the one backed up.
backup_and_restore() {
  local dir token changes key
  dir="$(mktemp -d)"
  note "before the backup"
  blob "a photo before the backup"
  [[ "$(fetch "a photo before the backup")" == "a photo before the backup" ]] || { echo "a blob does not read back" >&2; return 1; }
  token="$(curl -sf -H "Authorization: Bearer $access" localhost:8080/api/v1/sync/changes | sed -E 's/.*"token":"([^"]+)".*/\1/')"
  key="$(vapid_key)"
  [[ "${#key}" == 87 ]] || { echo "no VAPID key: '$key'" >&2; return 1; }
  ./backup.sh "$dir/backup" "${files[@]}"
  note "after the backup"
  blob "a photo after the backup"
  ./restore.sh "$dir/backup" "${files[@]}"
  ready 200
  changes="$(curl -sf -H "Authorization: Bearer $access" "localhost:8080/api/v1/sync/changes?token=$token")"
  grep -q '"reset":true' <<<"$changes" || { echo "the restore did not reset sync tokens" >&2; return 1; }
  grep -q 'before the backup' <<<"$changes" || { echo "the restore lost the backed-up note" >&2; return 1; }
  if grep -q 'after the backup' <<<"$changes"; then echo "the restore kept a later note" >&2; return 1; fi
  [[ "$(fetch "a photo before the backup")" == "a photo before the backup" ]] || { echo "the restore lost a blob" >&2; return 1; }
  if fetch "a photo after the backup" >/dev/null; then echo "the restore kept a later blob" >&2; return 1; fi
  [[ "$(vapid_key)" == "$key" ]] || { echo "the restore changed the push key" >&2; return 1; }
  rm -rf "$dir"
}

run() {
  local name="$1"; shift
  echo "== $name"
  trap 'docker compose '"$*"' logs server | tail -40; docker compose '"$*"' down -v' EXIT
  files=()
  for arg in "$@"; do [[ "$arg" == -f ]] || files+=("$arg"); done
  if [[ "${KPUI_SMOKE_BUILD:-1}" == 0 ]]; then
    docker compose "$@" up -d --quiet-pull
  else
    docker compose "$@" up -d --build --quiet-pull
  fi
  ready 200
  docker compose "$@" restart server
  ready 200
  first_account "$@"
  backup_and_restore
  if docker compose "$@" config --services | grep -qx postgres; then
    docker compose "$@" stop postgres
    ready 503
    docker compose "$@" start postgres
    ready 200
  fi
  if docker compose "$@" config --services | grep -qx s3; then
    docker compose "$@" stop s3
    ready 503
    docker compose "$@" start s3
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
run s3 -f compose.yaml -f compose.s3.yaml
