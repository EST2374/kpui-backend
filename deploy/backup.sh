#!/usr/bin/env bash
# Backs up a running installation into a new directory: the database (SQLite with the server's
# own consistent copy, PostgreSQL with pg_dump), then the blobs of the file store. Blobs are
# named by their content and deleted only a week after nothing refers to them, so a copy taken
# after the database has every blob the database names. Blobs in S3 are backed up with the
# bucket (docs/DEPLOYMENT.md). With the chat, also the homeserver's database and files. The settings
# and secrets (.env) come along.
#
#   ./backup.sh <new directory>
#
# It backs up the installation it lies in. Copy the directory off the server afterwards (the
# deployment guide shows restic); restore it with restore.sh.
set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "Usage: $0 <new directory>   (the Compose files are no longer named: .env says what runs)" >&2
  exit 2
fi
# Whoever reads the backup reads everything: it is for its owner alone.
umask 077
target="$(mkdir -p "$1" && cd "$1" && pwd)"
cd "$(dirname "${BASH_SOURCE[0]}")"
compose=(docker compose)
# Asked once and kept: in a pipe to `grep -q`, which leaves at the first match, Compose can be ended
# while it still writes, and with `pipefail` a service that is there then counts as missing.
services="$("${compose[@]}" config --services)"

if [[ -n "$(ls -A "$target")" ]]; then
  echo "$target is not empty; back up into a new directory" >&2
  exit 1
fi

if grep -qx postgres <<<"$services"; then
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
if grep -qx matrix <<<"$services"; then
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
if [[ -f .env ]]; then cp .env "$target/env"; fi
date -u +%Y-%m-%dT%H:%M:%SZ > "$target/created"
echo "Backed up to $target"
