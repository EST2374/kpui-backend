#!/usr/bin/env bash
# Backs up a running installation into a new directory: the database (SQLite with the server's
# own consistent copy, PostgreSQL with pg_dump), then the blobs of the file store. Blobs are
# named by their content and deleted only a week after nothing refers to them, so a copy taken
# after the database has every blob the database names. Blobs in S3 are backed up with the
# bucket (docs/DEPLOYMENT.md). With compose.matrix.yaml, also the homeserver's database and files.
#
#   deploy/backup.sh <dir> [compose files...]
#   deploy/backup.sh /backups/2026-12-19                          (SQLite: compose.yaml)
#   deploy/backup.sh /backups/2026-12-19 compose.yaml compose.postgres.yaml
#
# Compose files are relative to deploy/. Copy the directory off the server afterwards (the
# deployment guide shows restic); restore it with deploy/restore.sh.
set -euo pipefail

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <dir> [compose files...]" >&2
  exit 2
fi
target="$(mkdir -p "$1" && cd "$1" && pwd)"
shift
cd "$(dirname "${BASH_SOURCE[0]}")"
files=("${@:-compose.yaml}")
compose=(docker compose)
for f in "${files[@]}"; do compose+=(-f "$f"); done

if [[ -n "$(ls -A "$target")" ]]; then
  echo "$target is not empty; back up into a new directory" >&2
  exit 1
fi

if "${compose[@]}" config --services | grep -qx postgres; then
  # Custom format: compressed, and pg_restore can restore it into an existing database.
  "${compose[@]}" exec -T postgres pg_dump -U kpui -d kpui --format=custom > "$target/kpui.pgdump"
  echo "postgresql" > "$target/database"
else
  # VACUUM INTO inside the container: a consistent copy while the server keeps serving.
  copy="/data/backup-$$.db"
  "${compose[@]}" exec -T server /opt/kpui-backend/bin/kpui-backend admin backup "$copy"
  "${compose[@]}" exec -T server sh -c "cat '$copy' && rm -f '$copy'" > "$target/kpui.db"
  echo "sqlite" > "$target/database"
fi
if [[ "$("${compose[@]}" exec -T server sh -c 'echo "${KPUI_BLOBS_STORE:-file}"')" == "s3" ]]; then
  echo "s3" > "$target/blobs"
else
  "${compose[@]}" exec -T server sh -c 'mkdir -p /data/blobs && tar -C /data -cf - blobs' > "$target/blobs.tar"
  echo "file" > "$target/blobs"
fi
if "${compose[@]}" config --services | grep -qx matrix; then
  # The homeserver makes a consistent copy of its database when it gets this signal
  # (`signal_execute` in matrix/tuwunel.toml). Its files never change once they are there, so
  # they are copied after the database, like the blobs. After kpui-backend's own database, so
  # that everybody who has a Matrix name there exists here.
  "${compose[@]}" run --rm -T matrix-files 'rm -rf /var/lib/tuwunel/checkpoint'
  "${compose[@]}" kill -s SIGUSR2 matrix
  "${compose[@]}" run --rm -T matrix-files 'cd /var/lib/tuwunel
    for i in $(seq 1 120); do [ -f checkpoint/CURRENT ] && break; sleep 0.5; done
    [ -f checkpoint/CURRENT ] || { echo "the homeserver made no checkpoint" >&2; exit 1; }
    mkdir -p media && tar -cf - checkpoint media && rm -rf checkpoint' > "$target/matrix.tar"
fi
date -u +%Y-%m-%dT%H:%M:%SZ > "$target/created"
echo "Backed up to $target"
