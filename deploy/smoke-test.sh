#!/usr/bin/env bash
# Has the image set installations up (`kpui-backend setup`), starts them with Compose on SQLite, on PostgreSQL, with blobs in S3 (SeaweedFS) and with the
# Matrix homeserver (signing in there, its backup, erasing an account there), and
# checks that it becomes ready, survives a restart, stores and reads a blob, makes thumbnails of a
# picture, checks a signature over a device's keys, stores a contact over CardDAV and an event
# over CalDAV, backs up and restores, and goes unready (503) while PostgreSQL or S3 is down. Caddy,
# which needs a domain, runs by itself: what it logs while the server is down names no client. CI
# runs it after building the image; it catches what the tests cannot, such as a JDK module missing
# from the jlink runtime or a container setting that breaks the SQLite driver.
#
#   deploy/smoke-test.sh          (uses ports 8080 and 8008 on localhost; removes its volumes afterwards)
#
# The installations are Compose projects of their own name (kpui-smoke), so that one that runs here is
# never touched.
#
# KPUI_SMOKE_BUILD=0 starts an image built before (kpui-backend:dev) instead of building it.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
export COMPOSE_PROJECT_NAME=kpui-smoke

ready() {
  for _ in $(seq 1 120); do
    if [[ "$(curl -s -o /dev/null -w '%{http_code}' localhost:8080/readyz)" == "$1" ]]; then return 0; fi
    sleep 0.5
  done
  echo "readyz did not answer $1" >&2
  return 1
}

# Registers the first account with the token that `admin first-account` shows, then reads it with the
# access token: Argon2id, the database and the token lookup in the real image.
first_account() {
  local body
  local setup
  setup="$(docker compose exec -T server kpui-backend admin first-account | sed -nE 's/^Invite: ([A-Za-z0-9_-]{43})$/\1/p')"
  [[ -n "$setup" ]] || { echo "no token for the first account" >&2; return 1; }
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

# A JPEG of 32 x 24 pixels: the server reads it with ImageIO (java.desktop in the jlink runtime,
# headless) and stores its two thumbnails as blobs (B9).
SMOKE_JPEG='/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAoHBwgHBgoICAgLCgoLDhgQDg0NDh0VFhEYIx8lJCIfIiEmKzcvJik0KSEiMEExNDk7Pj4+JS5ESUM8SDc9Pjv/2wBDAQoLCw4NDhwQEBw7KCIoOzs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozv/wAARCAAYACADASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDlaKzf7Y/6Yf8Aj/8A9aj+2P8Aph/4/wD/AFqP9V82/wCfX/k0f8z9I/1iyv8A5+/+Sy/yMyiiiv2Y/JgooooAKKKKAP/Z'

# Uploads SMOKE_JPEG and has the server analyse it.
photo() {
  local file hash id
  file="$(mktemp)"
  base64 -d <<<"$SMOKE_JPEG" >"$file"
  hash="$(sha256sum "$file" | cut -d' ' -f1)"
  id="$(curl -sf -H "Authorization: Bearer $access" -H 'Content-Type: application/json' "localhost:8080/api/v1/spaces/$space/uploads" \
    -d '{"sha256":"'"$hash"'","size":'"$(wc -c <"$file")"'}' | sed -E 's/.*"id":"([^"]+)".*/\1/')"
  curl -sf -X PATCH -H "Authorization: Bearer $access" -H 'Upload-Offset: 0' -H 'Content-Type: application/offset+octet-stream' \
    --data-binary "@$file" "localhost:8080/api/v1/uploads/$id" | grep -q '"complete":true' \
    || { echo "uploading a picture failed" >&2; return 1; }
  rm -f "$file"
  curl -sf -X POST -H "Authorization: Bearer $access" "localhost:8080/api/v1/spaces/$space/blobs/$hash/analysis" \
    | grep -q '"large":{"sha256":"[0-9a-f]\{64\}","size":[0-9]*,"width":32,"height":24' \
    || { echo "the server cannot make thumbnails" >&2; return 1; }
}

b64url() { base64 -w0 | tr '+/' '-_' | tr -d '='; }

# Sets random encryption keys and the signing key of the Ed25519 key in file $2 for the device
# with the access token $1.
device_keys() {
  curl -sf -o /dev/null -X PUT -H "Authorization: Bearer $1" -H 'Content-Type: application/json' localhost:8080/api/v1/devices/current/keys \
    -d '{"encryption_key":"'"$(head -c 32 /dev/urandom | b64url)"'","signing_key":"'"$(openssl pkey -in "$2" -pubout -outform DER | tail -c 32 | b64url)"'"}' \
    || { echo "setting device keys failed" >&2; return 1; }
}

# A second device of the account sets keys, and the first vouches for them with a signature made
# by OpenSSL: Ed25519 in the image's runtime (B12; jdk.crypto.ec on JDK 21).
verify_device() {
  local dir body second device account keys
  dir="$(mktemp -d)"
  openssl genpkey -algorithm ed25519 -out "$dir/first.pem"
  openssl genpkey -algorithm ed25519 -out "$dir/second.pem"
  body="$(curl -sf -H 'Content-Type: application/json' localhost:8080/api/v1/auth/login \
    -d '{"username":"admin","password":"smoke-test-password","device":{"name":"Second device","platform":"linux"}}')" \
    || { echo "signing in a second device failed" >&2; return 1; }
  second="$(sed -E 's/.*"access_token":"([^"]+)".*/\1/' <<<"$body")"
  device_keys "$access" "$dir/first.pem"
  device_keys "$second" "$dir/second.pem"
  keys="$(curl -sf -H "Authorization: Bearer $second" localhost:8080/api/v1/devices/current/keys)"
  device="$(sed -E 's/.*"device_id":"([^"]+)".*/\1/' <<<"$keys")"
  account="$(sed -E 's/.*"account_id":"([^"]+)".*/\1/' <<<"$keys")"
  printf 'kpui-key-signature-v1\ndevice\n%s\n%s\n%s\n%s\n' "$device" "$account" \
    "$(sed -E 's/.*"encryption_key":"([^"]+)".*/\1/' <<<"$keys")" "$(sed -E 's/.*"signing_key":"([^"]+)".*/\1/' <<<"$keys")" >"$dir/message"
  openssl pkeyutl -sign -rawin -inkey "$dir/first.pem" -in "$dir/message" -out "$dir/signature"
  curl -sf -o /dev/null -H "Authorization: Bearer $access" -H 'Content-Type: application/json' localhost:8080/api/v1/keys/signatures \
    -d '{"subject":"device","subject_id":"'"$device"'","signer":"device","signature":"'"$(b64url <"$dir/signature")"'"}' \
    || { echo "the server does not take a device's signature" >&2; return 1; }
  rm -rf "$dir"
}

# Stores a contact over CardDAV with an API token, and finds it in the address book: the XML
# parser of the image's runtime (B13).
contact() {
  local token home book
  token="$(curl -sf -H "Authorization: Bearer $access" -H 'Content-Type: application/json' localhost:8080/api/v1/tokens \
    -d '{"name":"Smoke test","scopes":["contacts:read","contacts:write"],"expires_in_days":1,"password":"smoke-test-password"}' | sed -E 's/.*"token":"([^"]+)".*/\1/')"
  home="$(curl -sfL -u "admin:$token" -X PROPFIND -H 'Depth: 0' localhost:8080/.well-known/carddav | grep -oE '/dav/principals/[^<]+' | head -1)"
  home="${home/principals/addressbooks}"
  book="$(curl -sf -u "admin:$token" -X PROPFIND -H 'Depth: 1' "localhost:8080$home" | grep -oE "$home[^</]+/" | head -1)"
  [[ -n "$book" ]] || { echo "CardDAV shows no address book" >&2; return 1; }
  printf 'BEGIN:VCARD\r\nVERSION:3.0\r\nUID:smoke\r\nFN:Smoke Test\r\nEND:VCARD\r\n' \
    | curl -sf -o /dev/null -u "admin:$token" -H 'Content-Type: text/vcard' --data-binary @- -X PUT "localhost:8080${book}smoke.vcf" \
    || { echo "storing a contact over CardDAV failed" >&2; return 1; }
  curl -sf -u "admin:$token" -X REPORT "localhost:8080$book" \
    -d '<C:addressbook-query xmlns="DAV:" xmlns:C="urn:ietf:params:xml:ns:carddav"><prop><C:address-data/></prop><C:filter><C:prop-filter name="FN"><C:text-match>smoke</C:text-match></C:prop-filter></C:filter></C:addressbook-query>' \
    | grep -q 'FN:Smoke Test' || { echo "CardDAV does not find the contact" >&2; return 1; }
}

# Stores a weekly event in Vienna's time over CalDAV, and finds one of its summer occurrences: the
# time zones of the image's runtime (B14).
event() {
  local token calendar found
  token="$(curl -sf -H "Authorization: Bearer $access" -H 'Content-Type: application/json' localhost:8080/api/v1/tokens \
    -d '{"name":"Smoke test","scopes":["calendar:read","calendar:write"],"expires_in_days":1,"password":"smoke-test-password"}' | sed -E 's/.*"token":"([^"]+)".*/\1/')"
  calendar="$(curl -sfL -u "admin:$token" -X PROPFIND -H 'Depth: 0' localhost:8080/.well-known/caldav | grep -oE '/dav/principals/[^<]+' | head -1)"
  calendar="${calendar/principals/calendars}smoke/"
  curl -sf -o /dev/null -u "admin:$token" -X MKCALENDAR "localhost:8080$calendar" || { echo "making a calendar over CalDAV failed" >&2; return 1; }
  printf 'BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:smoke\r\nDTSTART;TZID=Europe/Vienna:20260105T180000\r\nDURATION:PT1H\r\nRRULE:FREQ=WEEKLY\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n' \
    | curl -sf -o /dev/null -u "admin:$token" -H 'Content-Type: text/calendar' --data-binary @- -X PUT "localhost:8080${calendar}smoke.ics" \
    || { echo "storing an event over CalDAV failed" >&2; return 1; }
  found="$(curl -sf -u "admin:$token" -X REPORT "localhost:8080$calendar" \
    -d '<C:calendar-query xmlns="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav"><prop><C:calendar-data><C:expand start="20260706T000000Z" end="20260707T000000Z"/></C:calendar-data></prop><C:filter><C:comp-filter name="VCALENDAR"><C:comp-filter name="VEVENT"><C:time-range start="20260706T160000Z" end="20260706T161500Z"/></C:comp-filter></C:comp-filter></C:filter></C:calendar-query>')"
  grep -q 'DTSTART:20260706T160000Z' <<<"$found" || { echo "CalDAV does not find the event at 18:00 in Vienna" >&2; return 1; }
}

# The server's VAPID key for push (B10), made at its first start: elliptic curves in the image.
vapid_key() {
  curl -sf -H "Authorization: Bearer $access" localhost:8080/api/v1/push/config | sed -E 's/.*"vapid_public_key":"([^"]+)".*/\1/'
}

# Signs first_account in at the homeserver the way the chat app does (the contract's tag `oidc`)
# and opens a room: $matrix is the Matrix access token, $room the room's id.
matrix_login() {
  local headers cookie location answer
  for _ in $(seq 1 120); do curl -sf -o /dev/null localhost:8008/_matrix/client/versions && break; sleep 0.5; done
  headers="$(curl -s -D - -o /dev/null 'localhost:8008/_matrix/client/v3/login/sso/redirect/matrix?redirectUrl=dev.kpui.chat:/signed-in' | tr -d '\r')"
  cookie="$(sed -nE 's/^set-cookie: ([^;]+).*/\1/Ip' <<<"$headers" | head -1)"
  # The issuer's name, `server`, is one of the Compose network: this machine says localhost.
  location="$(sed -nE 's/^location: (.*)/\1/Ip' <<<"$headers" | sed 's#^http://server:#http://localhost:#')"
  location="$(curl -sf -H "Authorization: Bearer $access" "$location" | sed -E 's/.*"redirect_to":"([^"]+)".*/\1/')"
  location="$(curl -s -D - -o /dev/null -H "Cookie: $cookie" "$location" | tr -d '\r' | sed -nE 's/^location: (.*)/\1/Ip')"
  answer="$(curl -sf -H 'Content-Type: application/json' localhost:8008/_matrix/client/v3/login \
    -d '{"type":"m.login.token","token":"'"$(sed -E 's/.*loginToken=([^&]+).*/\1/' <<<"$location")"'"}')" \
    || { echo "signing in at the homeserver failed: '$location'" >&2; return 1; }
  grep -q '"user_id":"@admin:smoke.test"' <<<"$answer" || { echo "not the account's Matrix name: $answer" >&2; return 1; }
  matrix="$(sed -E 's/.*"access_token":"([^"]+)".*/\1/' <<<"$answer")"
  room="$(curl -sf -H "Authorization: Bearer $matrix" -H 'Content-Type: application/json' localhost:8008/_matrix/client/v3/createRoom -d '{}' \
    | sed -E 's/.*"room_id":"([^"]+)".*/\1/')"
}

# Says $1 in the room, or prints what was said there.
matrix_say() {
  curl -sf -o /dev/null -X PUT -H "Authorization: Bearer $matrix" -H 'Content-Type: application/json' \
    "localhost:8008/_matrix/client/v3/rooms/$room/send/m.room.message/$(uuid)" -d '{"msgtype":"m.text","body":"'"$1"'"}'
}
matrix_heard() {
  curl -sf -H "Authorization: Bearer $matrix" "localhost:8008/_matrix/client/v3/rooms/$room/messages?dir=b&limit=50"
}

# The restored homeserver has the room as it was, and erasing the account erases the Matrix user.
matrix_restored_and_erased() {
  local heard
  for _ in $(seq 1 120); do curl -sf -o /dev/null localhost:8008/_matrix/client/versions && break; sleep 0.5; done
  heard="$(matrix_heard)" || { echo "the restore lost the Matrix device or its room" >&2; return 1; }
  grep -q 'said before the backup' <<<"$heard" || { echo "the restore lost a message" >&2; return 1; }
  if grep -q 'said after the backup' <<<"$heard"; then echo "the restore kept a later message" >&2; return 1; fi
  curl -sf -X DELETE -H "Authorization: Bearer $access" -H 'Content-Type: application/json' localhost:8080/api/v1/account \
    -d '{"password":"smoke-test-password"}' || { echo "erasing the account failed" >&2; return 1; }
  for _ in $(seq 1 60); do
    if [[ "$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $matrix" localhost:8008/_matrix/client/v3/account/whoami)" == 401 ]]; then return 0; fi
    sleep 0.5
  done
  echo "the erased account's Matrix user is still there" >&2
  return 1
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
  if [[ -n "${matrix:-}" ]]; then matrix_say "said before the backup"; fi
  ./backup.sh "$dir/backup"
  if [[ -n "${matrix:-}" ]]; then matrix_say "said after the backup"; fi
  note "after the backup"
  blob "a photo after the backup"
  ./restore.sh "$dir/backup"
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

# $1 names the run; the rest are the setup's options.
run() {
  local name="$1" dir; shift
  echo "== $name"
  dir="$(mktemp -d)"
  docker run --rm -u "$(id -u):$(id -g)" -v "$dir:/setup" kpui-backend:dev setup "$@"
  cd "$dir"
  trap 'docker compose logs server | tail -40; docker compose down -v' EXIT
  docker compose up -d --wait --quiet-pull
  ready 200
  docker compose restart server
  ready 200
  first_account
  photo
  verify_device
  contact
  event
  matrix=""
  # Kept in variables, here and for the log: a pipe to `grep -q`, which leaves at the first match, can
  # fail with `pipefail` although there is one, and the part or the error would be passed over.
  services="$(docker compose config --services)"
  if grep -qx matrix <<<"$services"; then matrix_login; fi
  backup_and_restore
  if [[ -n "$matrix" ]]; then matrix_restored_and_erased; fi
  if grep -qx postgres <<<"$services"; then
    docker compose stop postgres
    ready 503
    docker compose start postgres
    ready 200
  fi
  if grep -qx s3 <<<"$services"; then
    docker compose stop s3
    ready 503
    docker compose start s3
    ready 200
  fi
  logged="$(docker compose logs server)"
  if grep -q '"level":"ERROR"' <<<"$logged"; then
    echo "The server logged errors" >&2
    return 1
  fi
  docker compose down -v
  trap - EXIT
  cd - >/dev/null
  rm -rf "$dir"
  echo "ok"
}

# Caddy with the shipped Caddyfile and no server behind it, as during an update: its log says that a
# request could not be passed on, and neither who asked nor for what (docs/PRIVACY.md, rule 4). It
# gets no network, so it needs no port here and asks nobody for a certificate.
caddy_log() {
  local log=""
  echo "== caddy"
  docker run -d --network none --name kpui-smoke-caddy -v "$PWD/deploy/Caddyfile:/etc/caddy/Caddyfile:ro" \
    -e KPUI_DOMAIN=http://localhost -e KPUI_ACME_EMAIL=nobody@kpui.invalid \
    -e KPUI_NTFY_DOMAIN=http://ntfy.invalid -e KPUI_MATRIX_DOMAIN=http://matrix.invalid caddy:2-alpine >/dev/null
  trap 'docker rm -f kpui-smoke-caddy >/dev/null' EXIT
  for _ in $(seq 1 60); do
    docker exec kpui-smoke-caddy wget -q -O /dev/null -U smoke-agent 'http://localhost/api/v1/sync/changes?token=smoke-token' 2>/dev/null || true
    log="$(docker logs kpui-smoke-caddy 2>&1)"
    if grep -q '"status":502' <<<"$log"; then break; fi
    sleep 0.5
  done
  grep -q '"status":502' <<<"$log" || { echo "Caddy's log does not say that the server is down" >&2; return 1; }
  if grep -E '"(remote|client)_ip"|"remote_port"|smoke-agent|smoke-token' <<<"$log" >&2; then
    echo "Caddy logged who asked for what" >&2
    return 1
  fi
  docker rm -f kpui-smoke-caddy >/dev/null
  trap - EXIT
  echo "ok"
}

if [[ "${KPUI_SMOKE_BUILD:-1}" != 0 ]]; then docker build --quiet -f deploy/Dockerfile -t kpui-backend:dev .; fi

# Each of them by its name, or all of them.
for name in "${@:-sqlite postgresql s3 matrix caddy}"; do
  for one in $name; do
    case "$one" in
      sqlite) run sqlite --local ;;
      postgresql) run postgresql --local --postgres ;;
      s3) run s3 --local --s3 ;;
      matrix) run matrix --local --chat smoke.test ;;
      caddy) caddy_log ;;
      *) echo "no such run: $one" >&2; exit 2 ;;
    esac
  done
done
