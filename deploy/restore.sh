#!/usr/bin/env bash
# Restores a backup made by deploy/backup.sh into an installation, replacing its database and
# the blobs of the file store (blobs in S3 stay as the bucket has them), and renews the
# server's epoch so that every device resyncs in full (docs/architecture.md, "Pulling
# changes"). With compose.matrix.yaml, also the homeserver's database and files. Both are
# stopped meanwhile.
#
#   deploy/restore.sh <dir> [compose files...]     (the same compose files as the backup's)
set -euo pipefail

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <dir> [compose files...]" >&2
  exit 2
fi
source_dir="$(cd "$1" && pwd)"
shift
cd "$(dirname "${BASH_SOURCE[0]}")"
files=("${@:-compose.yaml}")
compose=(docker compose)
for f in "${files[@]}"; do compose+=(-f "$f"); done

kind="$(cat "$source_dir/database")"
if "${compose[@]}" config --services | grep -qx postgres; then installed=postgresql; else installed=sqlite; fi
if [[ "$kind" != "$installed" ]]; then
  echo "The backup is of $kind, the installation runs $installed" >&2
  exit 1
fi
if [[ -f "$source_dir/matrix.tar" ]] && ! "${compose[@]}" config --services | grep -qx matrix; then
  echo "The backup has a homeserver, the installation has none: add compose.matrix.yaml" >&2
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
