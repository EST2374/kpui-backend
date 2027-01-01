# Running kpui-backend

This guide takes an installation from an empty server to one that the apps can reach from
anywhere: a host in the EU, a domain, TLS, backups and updates. `docs/PRIVACY.md` says why each
step is there; an operator who runs the server for people outside their own household also
needs the texts and records listed at the end.

"First start" below is three commands; what comes before says what they need, and everything after
is for those who want more.

To try the apps against a server of your own first, without a domain or Docker, see
"On a laptop" at the end.

## What you need

- **A Linux host in the EU** (or in a country with an adequacy decision). One vCPU, 2 GB of
  memory and 20 GB of disk carry a family on SQLite; PostgreSQL wants another gigabyte of
  memory. Any provider that offers a data processing agreement (GDPR Art. 28) will do, for
  example Hetzner, netcup or OVH in a German or French data centre.
- **Encryption at rest** for the disk or volume that holds `/var/lib/docker`: LUKS on a
  dedicated server, or the provider's encrypted volumes. Until end-to-end encryption (B12) the
  database holds the content of notes and tasks in plain text.
- **Docker** with Compose 2.24 or newer (`docker compose version`), and a firewall that lets only
  ports 22, 80 and 443 in.
- **A domain** (or a subdomain) whose A and AAAA records point at the host, for example
  `kpui.example.org`.

## SQLite or PostgreSQL

SQLite in the server's own volume is the default and needs nothing else: one file, one
writer, backups while the server runs. Take PostgreSQL when more than a few dozen people use
the server, or when you already run and back up PostgreSQL elsewhere. Moving from one to the
other later means exporting and importing the accounts, so choose at the start.

## Where files and photos go

The bytes of files and photos (blobs) are kept in the data volume by default
(`/data/blobs`), beside the database: one volume to back up. To keep them elsewhere, use S3:

- **A hosted object store** in the EU (Hetzner Object Storage, or any S3-compatible one): make
  a bucket and a key for it, and set `KPUI_BLOBS_STORE=s3`, `KPUI_S3_ENDPOINT` (for example
  `https://fsn1.your-objectstorage.com`), `KPUI_S3_REGION`, `KPUI_S3_BUCKET`,
  `KPUI_S3_ACCESS_KEY` and `KPUI_S3_SECRET_KEY` (or `KPUI_S3_SECRET_KEY_FILE`) for the server.
  Set `KPUI_S3_PATH_STYLE=false` if the store wants `https://bucket.endpoint/` addresses. The
  provider then processes the files for you: it needs a data processing agreement (Art. 28).
- **SeaweedFS beside the server**, on another disk: `--s3` with the setup.

Switching an installation from one store to the other means copying the blobs over
(`<space id>/<two hex digits>/<hash>` on disk, `<space id>/<hash>` in the bucket). A file may
have 4 GiB (`KPUI_BLOBS_MAX_SIZE`); `KPUI_BLOBS_QUOTA` (for example `20G`) limits what the
spaces of one account may hold in all, and is off by default.

The server makes the thumbnails of pictures that a browser or a desktop client uploads (the
phones make their own). That is the one thing here that takes real memory, and it is bounded
for the 2 GB host above: at most two pictures at once, read line by line, a few hundred
megabytes in all. On a smaller host set `KPUI_PHOTOS_CONCURRENT=1`, and lower
`KPUI_PHOTOS_MAX_PROGRESSIVE_PIXELS` (36000000; a progressive JPEG of that size takes up to
220 MB outside the Java heap while it is decoded). Pictures beyond the limits simply get no
thumbnail from the server.

## First start

In a directory of its own on the host, for example `/srv/kpui`:

1. Set it up. It asks for the domain and what should run beside the server, checks whether the
   domain leads to this host and whether the ports are free, and writes `compose.yaml` and `.env`
   with every secret generated:

   ```sh
   docker run --rm -it --network host -u "$(id -u):$(id -g)" -v "$PWD:/setup" ghcr.io/est2374/kpui-backend setup
   ```

   It starts nothing and does not get Docker's socket, which would make it root on the host.
   `--network host` lets it see the host's addresses and ports. `setup --help` lists the options
   that answer the questions beforehand.

2. Start it. Caddy fetches the certificate from Let's Encrypt and redirects plain HTTP to HTTPS:

   ```sh
   docker compose up -d --wait
   ```

3. Make the first account, the admin's. This waits until the server answers at its domain, then
   shows a text and a QR code with the server's address and a token; paste the text in a kpui app
   (Sync, creating an account), or scan the code with the phone's camera and copy it from there.
   The token is valid for 24 hours and once, and a new one is made at every start and by this
   command until the first account exists:

   ```sh
   docker compose exec server kpui-backend admin first-account
   ```

   When it says that nothing answers, `docker compose logs caddy` has what Let's Encrypt found.

**Until the first release** there is no image to fetch. Build it once from a clone of this
repository, `docker build -f deploy/Dockerfile -t kpui-backend:dev .`, and write
`kpui-backend:dev` for its name in the first command.

`.env` says what runs (`COMPOSE_PROFILES`) and holds the settings and secrets; every later command is
`docker compose ...` in that directory. Keep a copy of `.env` away from the host: a restored
database is of no use without its secrets (`backup.sh` puts it into every backup).

To check from another machine: `curl https://kpui.example.org/readyz` answers
`{"status":"ok"}`, and `curl -I http://kpui.example.org/` redirects to HTTPS.

Further accounts come from invites: an admin makes one in the app (Sync, "Invite someone") or in the
live view, or on the server with
`docker compose exec server kpui-backend admin invite`. The app and the live
view list the invites nobody used yet, and withdraw one that went to the wrong person.

Someone who forgot their password gets a new one there with `admin reset-password <username>`,
and with `--totp-off` when the phone with the authenticator app is gone too. Nobody else can: the
server sends no mail. Devices, API tokens and passkeys go on working, and the command says how many
there are: after a stolen password, look through them in the app and remove what is not yours.

### Another reverse proxy

If the host already runs nginx, Traefik or another proxy, answer no to the question about Caddy
(or give `--own-proxy`) and point the proxy at `127.0.0.1:8080`, where the server is published
(`KPUI_PORT` in `.env` changes the port). It must:

- terminate TLS and redirect plain HTTP;
- set `X-Forwarded-For` to the client's address (nginx: `proxy_set_header X-Forwarded-For
  $remote_addr;`, not `$proxy_add_x_forwarded_for`): the server takes the last address there for
  its sign-in limits (`KPUI_HTTP_TRUST_FORWARDED_HEADERS`, which the setup turns on);
- not buffer `/api/v1/events`, a stream of Server-Sent Events (nginx: `proxy_buffering off;`
  and a `proxy_read_timeout` of a few minutes);
- allow request bodies of 64 MiB, the largest chunk of an upload (nginx:
  `client_max_body_size 64m;`);
- write no access log with client addresses, or drop them as `docs/PRIVACY.md` rule 4 says. Look at
  its error log too: most proxies write the address and the URL of each request there that they could
  not pass on, for example while the server restarts. The `Caddyfile` here takes both out.

## Passkeys

People can add passkeys in the apps and then sign in with a fingerprint or the screen lock
instead of the password. A passkey belongs to a domain, so the server needs to know its own:
the setup writes it into `.env` as `KPUI_PASSKEYS_RP_ID`. Without it passkeys are off, and the apps do not offer them. Changing the domain
later makes every passkey made before useless (passwords keep working).

- `KPUI_PASSKEYS_ORIGINS`: web pages that may use the passkeys, comma-separated, when they
  are not served from `https://<KPUI_DOMAIN>` itself.
- `KPUI_PASSKEYS_ANDROID_APPS`: the Android apps that may use them, comma-separated, each as
  its package and the SHA-256 of its signing certificate
  (`dev.kpui.app:AB:CD:...:EF`, as `keytool -printcert` or the app's release notes show it).
  The server names them in `https://<KPUI_DOMAIN>/.well-known/assetlinks.json`, which Android
  checks before an app may use the domain's passkeys; your proxy must pass that path through.
  An app you build and sign yourself needs its own fingerprint here.
- `KPUI_PASSKEYS_RP_NAME`: the name a phone shows beside the saved passkey (`kpui`).

A phone without a passkey provider (no Google services and no other password manager that
holds passkeys) cannot use them; the password stays.

## Contacts and calendars on phones and in mail programs (CardDAV, CalDAV)

Contacts sync with every app that speaks CardDAV and calendars with every one that speaks
CalDAV, such as DAVx⁵ on Android, the contacts and the calendar of an iPhone or a Mac, and
Thunderbird. There is nothing to turn on; it needs TLS, since most of them
refuse to sign in without. Each app gets a password of its own that opens contacts, calendars or both and nothing
else, and can be deleted alone: an API token, made on a device that is signed in here. Until
kpui's apps have a page for it, from a shell:

```sh
server=https://kpui.example.org
access=$(curl -s "$server/api/v1/auth/login" -H 'Content-Type: application/json' -d '{
  "username": "anna", "password": "...", "device": {"name": "Shell", "platform": "linux"}
}' | jq -r .access_token)
curl -s "$server/api/v1/tokens" -H "Authorization: Bearer $access" -H 'Content-Type: application/json' -d '{
  "name": "DAVx5", "scopes": ["contacts:read", "contacts:write", "calendar:read", "calendar:write"], "expires_in_days": 365, "password": "..."
}' | jq -r .token
```

An account with TOTP adds `"totp_code"` to the first request. Then, in the app:

- **Server or base URL**: `https://kpui.example.org`; the app finds the rest.
- **Username**: the account's. **Password**: the token (`kpui_pat_...`), never the account's own
  password, which is refused here.

The first address book is called "Contacts" and the first calendar "Calendar"; both can be
renamed, and the ones of shared spaces are listed with them. An app that keeps tasks apart from
events, as an iPhone does, makes a calendar for them itself. A token lasts a year at most, and the app asks for a password again after that.
Your proxy must pass on `/.well-known/carddav`, `/.well-known/caldav` and `/dav/` with every method (`PROPFIND`,
`REPORT`, ...), as Caddy does.

## One account for other servers (OpenID Connect)

The Matrix homeserver for chat (roadmap B15) signs people in with the accounts of this server,
which is its OpenID Connect provider. The provider is off until you set:

- `KPUI_OIDC_ISSUER`: the address the apps and the homeserver reach this server at, such as
  `https://kpui.example.org` (no path, no trailing slash). The homeserver reads
  `<issuer>/.well-known/openid-configuration`, so your proxy must pass that path and `/oidc/`
  through.
- `KPUI_OIDC_CLIENT_ID` and `KPUI_OIDC_CLIENT_SECRET` (or `KPUI_OIDC_CLIENT_SECRET_FILE`): the
  homeserver's name here and the secret both sides share, 32 characters or more
  (`openssl rand -base64 32`).
- `KPUI_OIDC_REDIRECT_URIS`: where the homeserver takes the answer of a sign-in,
  comma-separated; for Tuwunel `https://matrix.example.org/_tuwunel/sso/callback/<client id>`.

The homeserver learns an account's id, username and display name. People sign in from kpui's
apps on a device that is signed in here; there is no sign-in page for a browser, so Matrix
apps of others cannot use these accounts. The Compose files of the next section set all of this.

## The Matrix homeserver (chat)

The chat app speaks Matrix. With the profile `matrix` a homeserver for it runs beside the
server ([Tuwunel](https://github.com/matrix-construct/tuwunel), one small program with a
database of its own; it took 40 MB of memory with one person on it), under a domain of its own
(`matrix.<domain>` unless you say otherwise, with DNS records like the server's). The setup asks for
it. It also asks for the end of everybody's Matrix id, `@anna:example.org`, which can NEVER be
changed: take the domain and not a machine's name.

To add it to an installation that runs already, put `matrix` into `COMPOSE_PROFILES` and copy the
section "The chat's homeserver" from the `.env` that a setup with the chat writes into an empty
directory.

- **Nobody has to make a Matrix account.** Whoever opens the chat app on a device that is signed
  in here gets one, named like the account. Registration and passwords are off at the
  homeserver, and nobody there is an admin except kpui-backend itself.
- **The names stay taken.** When an account is erased, its Matrix user is erased as well, but a
  Matrix id is never given to someone else: the next `anna` is `@anna-2:example.org`.
- **No federation**: the homeserver talks to no other one, and people elsewhere cannot be
  written to. Rooms made now stay closed to other servers even if that is turned on later.
- **Encrypted**: every new room is end-to-end encrypted, so the server and its backups hold
  messages nobody can read there. Who is in which room, and when somebody writes, it does see.
- **Erasing while the homeserver is down** works: kpui-backend asks it again every ten minutes
  until it is done, and logs a warning (`The homeserver did not erase every deleted account`)
  each time it was not.
- **Another reverse proxy** than Caddy must pass on everything except `/_synapse/`, which is
  the homeserver's administration, and add the client's address to the end of
  `X-Forwarded-For` (`KPUI_MATRIX_IP_SOURCE` in `.env`).
- **Push** for chat takes the way through a UnifiedPush server like the rest (section "Push to
  phones in the background"); ntfy is a Matrix push gateway too. The homeserver refuses gateways
  at private addresses. The chat app does not use this yet, so it has not been tried.
- **A new version**: the image's version is fixed in `compose.yaml` and raised in this
  repository after its tests (`./gradlew :server:matrixTest`). The homeserver converts its
  database by itself and cannot go back, so back up first.

## Feedback from the apps (the project's own server only)

The apps' feedback form can post reports to a server that turns them into issues, for people
without a GitHub account. A family's installation leaves this off: the apps then send feedback
by e-mail to the project. To run it:

- `KPUI_FEEDBACK_GITHUB_REPOSITORY`: the repository the issues go to, as `owner/name`.
- `KPUI_FEEDBACK_GITHUB_TOKEN` (or `KPUI_FEEDBACK_GITHUB_TOKEN_FILE`): a fine-grained personal
  access token for that one repository with "Issues: read and write" and nothing else. Create
  the label `feedback` in the repository once.
- `KPUI_FEEDBACK_PER_HOUR` (5) and `KPUI_FEEDBACK_PER_HOUR_TOTAL` (60): how many reports one
  client address and everyone together may send in an hour. Behind a proxy, set
  `KPUI_HTTP_TRUST_FORWARDED_HEADERS=true`, or every sender shares one limit.
- `KPUI_FEEDBACK_CONTACT_RETENTION` (`90d`): how long an address a sender left is kept.

The apps are built with the route's address, `https://<your domain>/api/v1/feedback` (kpui's
`docs/USER-FEEDBACK.md`). An address a sender left to be answered at is not in the issue:
`kpui-backend admin feedback-contacts` lists them, `admin feedback-forget <issue number>`
deletes one.

## Push to phones in the background

An app in the foreground listens on its events stream; in the background an Android phone
gets a short message through UnifiedPush (no Google services needed). The message says only
that something changed, never what, and the app then syncs. The server posts it to the
endpoint the phone's distributor app handed out, so it needs nothing for phones that use a
public UnifiedPush server, such as ntfy.sh with the ntfy app from F-Droid.

To keep these messages on your own server as well, run ntfy beside it:

1. Add a second name for the host, for example `ntfy.kpui.example.org`, with the same A and
   AAAA records.
2. Say yes to the push server in the setup. In an installation that runs already, add `ntfy` to
   `COMPOSE_PROFILES` in `.env`, `KPUI_NTFY_DOMAIN=ntfy.kpui.example.org` and
   `KPUI_PUSH_ALLOWED_HOSTS=ntfy,ntfy.kpui.example.org`, which lets the server post to it even where
   the name resolves to an address in your own network, and start it (`docker compose up -d`).
3. Give each person an account there, which their phone's ntfy app signs in with:

   ```sh
   docker compose exec ntfy ntfy user add alice
   docker compose exec ntfy ntfy access alice 'up*' read-write
   ```

4. In the ntfy app, set your ntfy address as the default server and sign in; the kpui apps
   pick it as their distributor.

Anyone may post to a UnifiedPush topic (that is how the server delivers), but only signed-in
users can listen, and a topic's name is random and known only to the phone and the server.
`KPUI_PUSH_CONTACT` (a `mailto:` or `https:` address) tells public push servers who sends;
`KPUI_PUSH_MIN_INTERVAL` (30 seconds by default) is the least time between two messages to
one phone. The server signs its messages with a key it makes at its first start and keeps in
the database, so a restored backup keeps the phones' registrations working.

## Settings

The defaults are in `server/src/main/resources/kpui-defaults.conf`; `KPUI_*` variables
override them (the list is in `docker compose exec server kpui-backend --help`). Put them into
`.env` and run `docker compose up -d`: the server gets every setting named there. The retention periods
of `docs/PRIVACY.md` rule 7 are `KPUI_RETENTION_TOMBSTONES`, `KPUI_RETENTION_MUTATION_RESULTS`,
`KPUI_RETENTION_EXPIRED` and `KPUI_RETENTION_UNREFERENCED_BLOBS` (durations such as `90d`);
the job that applies them runs at start and then daily.

## Logs

The server writes one JSON line per request to standard output, without paths, addresses or
content. Caddy logs only the requests it could not pass on, without the client's address, the URL and
the headers. Docker keeps both logs; keep them 14 days with journald, in `/etc/docker/daemon.json`:

```json
{ "log-driver": "journald" }
```

and in `/etc/systemd/journald.conf`, `MaxRetentionSec=14day`, then restart `docker` and
`systemd-journald`. (Docker's default `json-file` driver limits by size only.)

## Backups

A server on SQLite with the file store backs itself up every day, into its data volume
(`KPUI_BACKUPS=true`, which the setup writes; "On a laptop" says what it keeps). That helps against
mistakes, not against a broken disk or a lost host, so it replaces nothing below.

`backup.sh`, beside `compose.yaml`, writes a consistent backup of the running installation into a new
directory: SQLite through the server's own copy (`admin backup`), PostgreSQL through
`pg_dump`, then the blobs of the file store as `blobs.tar`. Blobs are named by their content
and deleted only a week after nothing refers to them, so the copy taken after the database
holds every blob the database names. With the chat, the homeserver's
database and files follow as `matrix.tar`, taken while it runs. `.env` with its secrets comes along as
`env`, so whoever has a backup has everything. The script does not keep old backups; copy them off the host and
let the copy age out after 30 days, as the privacy policy promises.

Blobs in S3 are not in that directory. Back the bucket up on its own, at the same time (for
example `restic backup` of an `rclone mount`, or the provider's versioning with a 30-day
lifecycle rule): a restore of the database then finds the blobs it names.

A nightly run with [restic](https://restic.net/) to storage in the EU (a Hetzner Storage Box,
S3 at an EU provider) looks like this, as root, in `/etc/cron.d/kpui-backup` or a systemd
timer:

```sh
#!/bin/sh
set -e
dir="/var/backups/kpui/$(date -u +%Y-%m-%dT%H%M)"
/srv/kpui/backup.sh "$dir"
restic backup "$dir"
rm -rf "$dir"
restic forget --keep-within 30d --prune
```

restic encrypts the repository with its own password (`RESTIC_PASSWORD_FILE`); keep that
password somewhere other than the host. Try a restore on another machine once, and after
every major update.

## Restoring

```sh
restic restore latest --target /tmp/restore
/srv/kpui/restore.sh /tmp/restore/var/backups/kpui/<date>
```

On a new host, first make the installation's directory with the setup, and put the backup's `env` in
place of its `.env`: it has the secrets that the restored databases know. Do that before the first
start, since PostgreSQL keeps the password it was first started with.

`restore.sh` stops the server, replaces the database, renews the server's epoch
(`admin renew-epoch`) and starts it again. The epoch tells every device that the server went
back in time: each one resyncs in full on its next pull and sends again what the server lost,
instead of trusting sync tokens that point past the restored data. The apps do so from contract
0.23.0 on; **older ones delete from the device what the restored server does not have**, so update
them first, or keep them from syncing. A device whose sign-in was renewed after the backup has to be
signed in again, and goes on with what it had. What was deleted between the backup and the restore
comes back. The homeserver goes back to
the same moment: messages sent since are gone from it, and a Matrix device added since has to
sign in again.

## Updates

```sh
cd /srv/kpui
./backup.sh /var/backups/kpui/before-update
docker pull ghcr.io/est2374/kpui-backend
docker run --rm -u "$(id -u):$(id -g)" -v "$PWD:/setup" ghcr.io/est2374/kpui-backend setup
docker compose up -d --wait
```

In a directory with an installation, `setup` asks nothing: it writes the files of the new version and
its name into `.env`, and keeps every setting and secret.

The server migrates the database at start (Flyway); a migration that fails leaves the server
stopped and the database as it was, and the backup taken before is the way back. Read
`CHANGELOG.md` before an update. Update the host itself (`unattended-upgrades` on Debian and
Ubuntu) and pull new base images now and then (`docker compose pull`, then `up -d`).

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

## On a laptop

For trying the apps and watching what they do, the server also runs on a Linux computer without
Docker, a domain or root. It needs systemd and Java 21 or newer:

```sh
scripts/laptop.sh install
```

builds it, installs it for your user and adds "kpui Server" to the menu. That entry starts the
server and opens the live view (below) in the browser; its menu also stops it. The same from a
terminal: `~/.local/share/kpui-backend/laptop.sh start --open`, `stop`, `status`, `logs`. Run
`install` again after an update; what is stored stays, in `~/.local/share/kpui-backend/data`,
also after `uninstall`. The server does not start with the computer unless you say so
(`systemctl --user enable kpui-backend`).

The server answers only the computer itself, over plain HTTP, until you say otherwise. A phone reaches it over a USB cable
with USB debugging on: `start` (or "Connect the attached phone" in the entry's menu) has `adb` lead
the phone's `localhost:8080` to it. In the app's Sync page enter that address and the account you
made in the live view. Without the cable the app keeps working and syncs the next time.

### Over Wi-Fi

```sh
~/.local/share/kpui-backend/laptop.sh wifi on
```

(or "Allow phones over Wi-Fi" in the entry's menu) opens a second port, 8443, to the network the
computer is in. It speaks HTTPS with a certificate that the server made itself. The live view then
shows under "Connect a phone" an address and a code. In the app choose "Find it in my network", or
enter the address. The app shows the code of
the server it reached: go on only if both are the same, as this is what tells your server from
another machine that answers in its place. The app asks once and then trusts this server alone.

- A firewall on the computer has to let the port in, for example
  `sudo ufw allow from 192.168.0.0/16 to any port 8443 proto tcp`. For the apps to find the server
  by themselves, UDP port 5353 as well.
- The port is open in every network the computer joins, to everyone in it. They need a password to
  get anywhere, but in a network of strangers turn it off: `laptop.sh wifi off`.
- When the router gives the computer another address, the apps search for the server and go on
  there. Some networks (of guests, of schools) keep their devices apart: there nothing is found, and
  mostly nothing is reached either.
- The certificate is `home-network.p12` in the data directory. If it is lost, the server makes
  another one with another code, and the apps ask again.

From outside your network the apps need a domain, which is what the rest of this guide sets up.

Whoever forgot the password sets a new one with
`~/.local/share/kpui-backend/laptop.sh password <username>`.

### Its backups

The server backs itself up once a day, or as soon as it runs again, and before an update changes its
database; "Back up now" in the live view or `laptop.sh backup` makes one at once. A backup is a
folder with the database, the files and photos and the certificate; the live view shows when the last
one was made. All of the last two days are kept, then one a day for seven
days, then one a week for three weeks. Files and photos that did not change take no space again.

```sh
~/.local/share/kpui-backend/laptop.sh restore          # which there are
~/.local/share/kpui-backend/laptop.sh restore <name>   # put one back
~/.local/share/kpui-backend/laptop.sh backup /run/media/you/stick
```

- `restore` backs up what is there first, so a mistake can be undone the same way. What the apps got
  since the backup comes back from them; an app that says it is signed out has to be signed in again.
- The backups lie on the same disk as the data. They help against mistakes, not against a broken or
  stolen computer: for that, back up to a stick now and then as above, or set `KPUI_BACKUPS_DIR` in
  `server.env` to a folder on another disk. They are not encrypted, so mind who gets the stick.
- `KPUI_BACKUPS=false` in `server.env` turns them off.

## The live view

With `KPUI_LIVE_VIEW=true` (off by default; `scripts/laptop.sh` turns it on) the server has a page
at `/live`. An admin signs in there like on any other device and sees the server at work: the
requests as they are answered, the own devices and which are connected, and the own notes and other
items as they arrive. Of other accounts it shows only that they asked for something, not which
device and never what. On a public server leave it off unless you want to look: the page is
reachable by everyone, though it shows nothing without an admin's password. A reverse proxy must
not buffer `/api/v1/server/requests` either, as with `/api/v1/events`.
