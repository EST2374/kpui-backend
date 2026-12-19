# Running kpui-backend

This guide takes an installation from an empty server to one that the apps can reach from
anywhere: a host in the EU, a domain, TLS, backups and updates. `docs/PRIVACY.md` says why each
step is there; an operator who runs the server for people outside their own household also
needs the texts and records listed at the end.

The commands are run from a clone of this repository on the server. There is no published
image yet (the first release is on the roadmap), so the image is built there.

## What you need

- **A Linux host in the EU** (or in a country with an adequacy decision). One vCPU, 2 GB of
  memory and 20 GB of disk carry a family on SQLite; PostgreSQL wants another gigabyte of
  memory. Any provider that offers a data processing agreement (GDPR Art. 28) will do, for
  example Hetzner, netcup or OVH in a German or French data centre.
- **Encryption at rest** for the disk or volume that holds `/var/lib/docker`: LUKS on a
  dedicated server, or the provider's encrypted volumes. Until end-to-end encryption (B12) the
  database holds the content of notes and tasks in plain text.
- **Docker** with Compose v2 (`docker compose version`), git, and a firewall that lets only
  ports 22, 80 and 443 in.
- **A domain** (or a subdomain) whose A and AAAA records point at the host, for example
  `kpui.example.org`.

## SQLite or PostgreSQL

SQLite in the server's own volume is the default and needs nothing else: one file, one
writer, backups while the server runs. Take PostgreSQL when more than a few dozen people use
the server, or when you already run and back up PostgreSQL elsewhere. Moving from one to the
other later means exporting and importing the accounts, so choose at the start.

## First start

1. Clone the repository and create `deploy/.env` (never committed; Compose reads it for
   every file in `deploy/`):

   ```sh
   git clone https://github.com/EST2374/kpui-backend.git && cd kpui-backend
   cat > deploy/.env <<'ENV'
   KPUI_DOMAIN=kpui.example.org
   KPUI_ACME_EMAIL=you@example.org
   # Only with PostgreSQL: a long random password, for example from `openssl rand -base64 32`.
   KPUI_DB_PASSWORD=...
   ENV
   chmod 600 deploy/.env
   ```

2. Start the server behind Caddy, which fetches the certificate from Let's Encrypt and
   redirects plain HTTP to HTTPS:

   ```sh
   # SQLite
   docker compose -f deploy/compose.yaml -f deploy/compose.caddy.yaml up -d --build
   # PostgreSQL
   docker compose -f deploy/compose.yaml -f deploy/compose.postgres.yaml -f deploy/compose.caddy.yaml up -d --build
   ```

   Keep the same list of files for every later command; an alias saves typing it.

3. Read the setup token from the log and register the first account, an admin, in the app
   (or with `curl`, as `deploy/smoke-test.sh` does). The token is valid for 24 hours and is
   replaced by a new one at every start until the first account exists.

   ```sh
   docker compose -f deploy/compose.yaml -f deploy/compose.caddy.yaml logs server | grep -A1 "setup token"
   ```

4. Check from another machine: `curl https://kpui.example.org/readyz` answers
   `{"status":"ok"}`, and `curl -I http://kpui.example.org/` redirects to HTTPS.

Further accounts come from invites: an admin makes one in the app, or on the server with
`docker compose ... exec server /opt/kpui-backend/bin/kpui-backend admin invite`.

### Another reverse proxy

If the host already runs nginx, Traefik or another proxy, leave `compose.caddy.yaml` out and
point the proxy at `127.0.0.1:8080` (where `compose.yaml` publishes the server). It must:

- terminate TLS and redirect plain HTTP;
- set `X-Forwarded-For` to the client's address (nginx: `proxy_set_header X-Forwarded-For
  $remote_addr;`, not `$proxy_add_x_forwarded_for`), and the server must be told so with
  `KPUI_HTTP_TRUST_FORWARDED_HEADERS=true`, or every client shares the proxy's sign-in limits;
- not buffer `/api/v1/events`, a stream of Server-Sent Events (nginx: `proxy_buffering off;`
  and a `proxy_read_timeout` of a few minutes);
- allow request bodies of 16 MiB (nginx: `client_max_body_size 16m;`);
- write no access log with client addresses, or drop them as `docs/PRIVACY.md` rule 4 says.

## Settings

The defaults are in `server/src/main/resources/kpui-defaults.conf`; `KPUI_*` variables
override them (the list is in `kpui-backend --help`). Put them under `environment:` of the
`server` service in a Compose file of your own, passed after the others. The retention periods
of `docs/PRIVACY.md` rule 7 are `KPUI_RETENTION_TOMBSTONES`, `KPUI_RETENTION_MUTATION_RESULTS`
and `KPUI_RETENTION_EXPIRED` (durations such as `90d`); the job that applies them runs at
start and then daily.

## Logs

The server writes one JSON line per request to standard output, without paths, addresses or
content. Docker keeps it; keep it 14 days with journald, in `/etc/docker/daemon.json`:

```json
{ "log-driver": "journald" }
```

and in `/etc/systemd/journald.conf`, `MaxRetentionSec=14day`, then restart `docker` and
`systemd-journald`. (Docker's default `json-file` driver limits by size only.)

## Backups

`deploy/backup.sh` writes a consistent backup of the running installation into a new
directory: SQLite through the server's own copy (`admin backup`), PostgreSQL through
`pg_dump`. From B6 on it also copies the blobs. It does not keep old backups; copy them off the
host and let the copy age out after 30 days, as the privacy policy promises.

A nightly run with [restic](https://restic.net/) to storage in the EU (a Hetzner Storage Box,
S3 at an EU provider) looks like this, as root, in `/etc/cron.d/kpui-backup` or a systemd
timer:

```sh
#!/bin/sh
set -e
cd /srv/kpui-backend
dir="/var/backups/kpui/$(date -u +%Y-%m-%dT%H%M)"
deploy/backup.sh "$dir" compose.yaml compose.caddy.yaml
restic backup "$dir"
rm -rf "$dir"
restic forget --keep-within 30d --prune
```

The compose files after the directory are those of the installation, relative to `deploy/`.
restic encrypts the repository with its own password (`RESTIC_PASSWORD_FILE`); keep that
password somewhere other than the host. Try a restore on another machine once, and after
every major update.

## Restoring

```sh
restic restore latest --target /tmp/restore
deploy/restore.sh /tmp/restore/var/backups/kpui/<date> compose.yaml compose.caddy.yaml
```

`deploy/restore.sh` stops the server, replaces the database, renews the server's epoch
(`admin renew-epoch`) and starts it again. The epoch tells every device that the server went
back in time: each one resyncs in full on its next pull and sends again what the server lost,
instead of trusting sync tokens that point past the restored data. Changes made between the
backup and the restore survive only on the devices that made them.

## Updates

```sh
cd /srv/kpui-backend
deploy/backup.sh /var/backups/kpui/before-update compose.yaml compose.caddy.yaml
git pull
docker compose -f deploy/compose.yaml -f deploy/compose.caddy.yaml up -d --build
```

The server migrates the database at start (Flyway); a migration that fails leaves the server
stopped and the database as it was, and the backup taken before is the way back. Read
`CHANGELOG.md` before an update. Update the host itself (`unattended-upgrades` on Debian and
Ubuntu) and pull new base images now and then (`docker compose ... pull`, then `up -d`).

## Serving people outside your household

A family's own server is outside the GDPR (Art. 2(2)(c)). Once the server is for others, the
operator is the controller and needs, before the first account:

- a privacy policy (Art. 13): who runs the server, what is stored and for how long (the table
  in `docs/PRIVACY.md`), the host and its location, the rights of access, export and erasure
  and how to use them in the app, and a contact;
- an imprint where the country's law asks for one (in Germany, § 5 DDG);
- a record of processing activities (Art. 30), for which the same table is the start;
- a data processing agreement with the host (Art. 28), and with the backup storage's provider;
- a plan for a breach: who decides, and reporting to the supervisory authority within 72 hours
  (Art. 33).

These texts must be checked by someone who knows the law; this guide is engineering advice,
not legal advice.
