#!/usr/bin/env bash
# Restores a backup made by backup.sh into the installation it lies in, replacing its database and
# the blobs of the file store (blobs in S3 stay as the bucket has them), and renews the
# server's epoch so that every device resyncs in full (docs/architecture.md, "Pulling
# changes"). With the chat, also the homeserver's database and files. Both are
# stopped meanwhile.
#
#   ./restore.sh <dir>
#
# On a new host, first put the backup's `env` back as .env: it has the secrets that the restored
# databases know, and says what runs.
set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "Usage: $0 <directory of a backup>" >&2
  exit 2
fi
source_dir="$(cd "$1" && pwd)"
cd "$(dirname "${BASH_SOURCE[0]}")"
compose=(docker compose)
# Asked once and kept: in a pipe to `grep -q`, which leaves at the first match, Compose can be ended
# while it still writes, and with `pipefail` a service that is there then counts as missing.
services="$("${compose[@]}" config --services)"

kind="$(cat "$source_dir/database")"
if grep -qx postgres <<<"$services"; then installed=postgresql; else installed=sqlite; fi
if [[ "$kind" != "$installed" ]]; then
  echo "The backup is of $kind, the installation runs $installed" >&2
  exit 1
fi
if [[ -f "$source_dir/matrix.tar" ]] && ! grep -qx matrix <<<"$services"; then
  echo "The backup has a homeserver, the installation has none: it needs the profile matrix in .env" >&2
  exit 1
fi

"${compose[@]}" stop server
if [[ "$kind" == "postgresql" ]]; then
  "${compose[@]}" up -d --wait postgres
  "${compose[@]}" exec -T postgres pg_restore -U kpui -d kpui --clean --if-exists --no-owner < "$source_dir/kpui.pgdump"
else
  # Written by the server's own user, so that it owns the file. The old database's WAL files
  # belong to it; left beside the restored file they would be replayed into it.
  "${compose[@]}" run --rm --no-deps -T --entrypoint sh server \
    -c 'rm -f /data/kpui.db /data/kpui.db-wal /data/kpui.db-shm && cat > /data/kpui.db' < "$source_dir/kpui.db"
fi
if [[ -f "$source_dir/blobs.tar" ]]; then
  # Uploads in progress start again from their first byte: their files are not in the backup.
  "${compose[@]}" run --rm --no-deps -T --entrypoint sh server \
    -c 'rm -rf /data/blobs /data/uploads && tar -C /data -xf -' < "$source_dir/blobs.tar"
fi
if [[ -f "$source_dir/matrix.tar" ]]; then
  "${compose[@]}" stop matrix
  "${compose[@]}" run --rm -T matrix-files 'cd /var/lib/tuwunel && find . -mindepth 1 -delete &&
    tar -xf - && mv checkpoint/* . && rm -rf checkpoint' < "$source_dir/matrix.tar"
  # Keys that were handed out once since the backup must not be handed out again: the devices
  # upload new ones.
  "${compose[@]}" run --rm --no-deps -T matrix --maintenance --execute "users clear-one-time-keys" --execute "server shutdown"
  "${compose[@]}" start matrix
fi
"${compose[@]}" run --rm --no-deps server admin renew-epoch
"${compose[@]}" start server
echo "Restored $source_dir; devices will resync in full"
