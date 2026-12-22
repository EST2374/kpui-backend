# Roadmap

The server grows in vertical slices: each item that an app sees is built with its counterpart
in [kpui](https://github.com/EST2374/kpui) and checked from that app on the desktop and on the
phone. Items are numbered B1, B2, ...; each has an issue (`backlog/issues.tsv`). Where a kpui
issue already asked for the server side, the item names it (`kpui#220`), and the kpui issue
keeps the app's side.

## Status

### Phase 1: the MVP (notes and tasks in sync between devices)

- [x] B0 Scaffold, CI and a local server
- [x] B1 Accounts, devices and sessions · Depends on: B0
- [x] B2 The sync engine · Depends on: B1
- [x] B3 Notes and tasks as collections · Depends on: B2
- [ ] B4 The first slice in kpui: notes and tasks sync · Depends on: B3 (work in kpui)
- [x] B5 Operations and privacy baseline · Depends on: B2 · Mirrors: kpui#219 (server side), kpui#269 (server side)

### Phase 2: files, photos, push, sharing, chat

- [x] B6 Blob storage and resumable uploads · Depends on: B2
- [x] B7 Shared spaces for a family · Depends on: B2
- [x] B8 Files (Drive) · Depends on: B6
- [x] B9 Photos: backup, albums, thumbnails, EXIF · Depends on: B6
- [x] B10 Push without Google (UnifiedPush) · Depends on: B2 · Mirrors: kpui#217 (server side)
- [x] B11 Passkeys, adding a device by QR code, API tokens · Depends on: B1
- [ ] B12 End-to-end encryption · Depends on: B7, B6
- [ ] B15 Chat on Matrix: a homeserver of our own without federation · Depends on: B0, B1 (sign-in through B1's accounts) · Mirrors: kpui#220 (C11)

### Phase 3: contacts, calendar, a hosted server

- [ ] B13 Contacts over CardDAV · Depends on: B1, D3 · Mirrors: kpui#233 (contacts sync)
- [ ] B14 Calendar over CalDAV · Depends on: B13 · Mirrors: kpui#233 (calendar sync)
- [ ] B16 A hosted server in the EU · Depends on: B5, B10, B12

Work order: B0 to B5 in order make the MVP; B4 is the moment the backend becomes real for an
app. Phase 2 follows the apps' needs (kpui's W4 Files and the photos app first); B15's
homeserver can start as soon as B0 is in, since kpui's messenger (C2, C11) needs a server to
sign in to.

## Decisions taken

- **D1 · Chat is Matrix, on a homeserver of our own without federation** (the maintainer,
  2026-12-18). kpui's messenger stays as `docs/MESSENGER-ROADMAP.md` designs it (Trixnity in the
  app). This repository runs the homeserver (Tuwunel) and its push path; it implements no chat
  of its own. Federation stays off at first: every message, member list and file stays on the
  own server, and erasure (GDPR Art. 17) is complete, which it cannot be once copies sit on
  other servers (Matrix's MSC4025). kpui-backend becomes the homeserver's OpenID Connect
  provider, so one account signs in to both. Turning federation on later is a configuration
  change plus a new privacy notice, and a decision of its own.
- **D3 · CardDAV and CalDAV are our own**, in Kotlin on the sync store (the maintainer,
  2026-12-22), not a DAV server beside this one: contacts then share the account, the backup,
  the export and the erasure with everything else, and the apps may use either protocol.

## Open decisions

- **D2 · Search.** Server-side full-text search (SQLite FTS5, PostgreSQL `tsvector`) works only
  on plaintext; with E2EE, search moves to the device. Decide with B12 whether the server
  keeps an index at all.
- **D4 · Federation for the chat.** Off since D1. Turning it on lets users reach anyone on
  Matrix, but copies of rooms then live on other servers, beyond erasure. Decide only when
  someone needs it, with a privacy notice that says so.

## Items

### B0 · Scaffold, CI and a local server

- Gradle (the same Gradle and Kotlin as kpui, JDK 21) with the modules B0 needs: `core`, `db`,
  `server`, `testing`; later items add theirs (`auth` with B1, `sync` with B2). Each applies the
  convention plugin in `build-logic/`, so compiler and test settings are written once.
- The server starts, migrates (waiting up to a minute for the database), and answers
  `/healthz` and `/readyz`; errors as problem details; one JSON log line per request with the
  route template, never the path or query; configuration from defaults, a file and `KPUI_*`
  variables (`KPUI_DB_PASSWORD_FILE` for secrets); an epoch in `server_state` for B2 and B5.
- `testing/`: fresh test databases on SQLite or PostgreSQL (by `-Pdb=`, Testcontainers), and a
  validator that checks every response of every route test against `api/openapi.yaml`;
  `ContractCoverageTest` with `api/not-implemented.txt`.
- `deploy/Dockerfile` (a jlink runtime, an unprivileged user, a read-only container),
  `deploy/compose.yaml` with SQLite and `deploy/compose.postgres.yaml` for PostgreSQL;
  `deploy/smoke-test.sh` starts both. MinIO comes with B6, the seed accounts with B1.
- CI (GitHub Actions): lint the contract, `./gradlew verify` on SQLite and on PostgreSQL, the
  smoke test of the image.
- Check: `docker compose -f deploy/compose.yaml up --build`, then `curl localhost:8080/readyz`.

### B1 · Accounts, devices and sessions

- The routes of the contract's `auth`, `account` and `devices` tags: sign in, refresh, sign
  out, register with an invite, list and revoke devices, the account itself.
- Setup token at first start, `admin create-user` and `admin invite` on the command line.
- `dev/seed.conf`: the accounts `alice` and `bob`, made when the server starts with `--dev`.
- A limit on request bodies for every route (B0 has no route that reads one).
- Argon2id; tokens as in the architecture (opaque, hashed, rotating refresh, reuse revokes the
  session); rate limits with growing delays.
- Tests: sign-in, refresh rotation and reuse, revoking a device ends its access at once, rate
  limits, every response against the contract.

### B2 · The sync engine

- Spaces (each account's personal one), entities, the space sequence, push and pull as in the
  architecture, idempotent mutations, tombstones and their purge, `epoch` and `reset`, the
  `events` stream.
- A collection registry that modules fill (name, payload schema, size limits).
- Tests: the convergence test (three simulated devices, random offline edits and random
  delivery orders, all end equal to the server), conflicts, retries after lost answers, a
  purge followed by `reset`, a restore followed by `reset`, access across accounts refused.

### B3 · Notes and tasks as collections

- `notes`: title, Markdown body, folder, tags, pinned, `trashed_at`; `note_folders`.
- `tasks`: title, notes, done, due date with time zone, reminder times, a list, checklist
  items, order; `task_lists`. Reminders fire on the devices (kpui's clock and notifications);
  the server stores them only.
- The payload schemas in the contract; limits (1 MB per note payload).
- The merge rules of both collections written down in the contract's descriptions, for the
  client to implement.

### B4 · The first slice in kpui: notes and tasks sync

Work in kpui, on its own branch and issue there; listed here because the MVP is done only
when it works.

- `examples/backend-client` in kpui: the client generated from the copied contract, the sync
  loop (pull on start, on an event and on a timer; push from a persistent queue), sign-in and
  the device list as screens any app can show, tokens in `Kpui.secrets`.
- kpui Notes (W3) syncs when an account is set up and works as before without one.
- Tests in kpui against a fake server; an integration test against `docker compose up`.
- Check: a note written offline on the phone appears on the desktop after reconnecting; the
  same note edited on both offline ends with nothing lost; revoking the phone in the desktop's
  device list signs it out.

### B5 · Operations and privacy baseline

- `deploy/backup.sh` and `deploy/restore.sh` for both databases and the blobs, with a restore
  test in CI; a restore changes the `epoch`.
- Export of all of an account's data (`POST /api/v1/account/export`, a ZIP of JSON and
  blobs) and erasure (`DELETE /api/v1/account`), as GDPR Articles 15, 17 and 20 ask.
- Retention jobs: tombstones, remembered mutation results, expired sessions and invites.
- `docs/PRIVACY.md` complete for what exists; the deployment guide (domain, TLS, an EU host,
  backups, updates).
- Server side of kpui#219 (C10) and kpui#269 (X4): the server makes no outgoing request except
  to push endpoints that devices registered, and a test checks it.

### B6 · Blob storage and resumable uploads

`BlobStore` on the file system and on S3; resumable uploads and ranged downloads; content
hashes per space; reference counting with a grace period; quotas per account.

### B7 · Shared spaces for a family

Spaces with members and roles (owner, editor, viewer), invitations between accounts, leaving
and removing; pulls include every space an account can read; a shared shopping list in kpui
as the check.

### B8 · Files (Drive)

`files` and `folders` collections over blobs: a tree, moving, renaming, the trash, versions
kept for 30 days. kpui's W4 Files gets a "server" location beside the phone's storage. WebDAV
access for desktop file managers is considered here.

### B9 · Photos: backup, albums, thumbnails, EXIF

Backup of the phone's camera folder (only new pictures, resumable, on Wi-Fi if the user wants),
deduplication by hash, thumbnails in two sizes, EXIF read on the server for plaintext uploads
(time, camera, place) and stored in the payload, albums as a collection. Locations are personal
data: they stay in the user's space and are left out of shared albums unless the user keeps
them.

### B10 · Push without Google (UnifiedPush)

Devices register a UnifiedPush endpoint; the server sends content-free messages (RFC 8030,
encrypted with RFC 8291 when the device gives keys); an ntfy server in the Compose file for
people who host their own distributor. Server side of kpui#217 (C8): the homeserver of B15
pushes to the same ntfy, which also serves as the Matrix push gateway for UnifiedPush, so
there is one push path for everything.

### B11 · Passkeys, adding a device by QR code, API tokens

WebAuthn as a second way to sign in; a signed-in device shows a QR code that signs a new one
in; TOTP as a second factor; API tokens with scopes and an expiry for scripts.

### B12 · End-to-end encryption

A key per space, wrapped for each member device's key pair; encrypted payloads and blobs;
thumbnails, EXIF and search on the devices; recovery with a key the user writes down; device
verification. The privacy page lists what the server still sees.

### B13 · Contacts over CardDAV

CardDAV for address books on the sync store (D3), so that kpui's Contacts (T7) and DAVx⁵ sync
with it and kpui's apps also work with other CardDAV servers.

Status: the server's side is done (the collections `address_books` and `contacts`, CardDAV
below `/dav/`, tokens for contacts only). Open is kpui's Contacts app: syncing these
collections, and CardDAV against other servers.

- Check: a contact made in kpui's Contacts is on another phone through DAVx⁵ and in
  Thunderbird, a change made there comes back, and one made offline on both sides loses nothing.

### B14 · Calendar over CalDAV

CalDAV for calendars and tasks (VTODO), recurring events and time zones; a kpui calendar app
uses it, and tasks may move from B3's collection to VTODO if the app wants that.

Status: the server's side is done (the collections `calendars` and `calendar_items`, CalDAV
below `/dav/`, series and time zones, free and busy times, tokens for calendars only). Open is
kpui's calendar app, and whether its tasks stay in B3's collection.

- Check: a weekly appointment made in kpui's calendar is on another phone through DAVx⁵ and in
  Thunderbird at the same hour before and after the clocks change; one occurrence moved there
  comes back moved, and the others stay.

### B15 · Chat on Matrix: a homeserver of our own without federation

The server side of kpui's messenger (D1). This repository implements no chat; it runs and
configures a Matrix homeserver beside kpui-backend. This is kpui's C11, moved here.

Status: this repository's side is done (the provider, the homeserver's Compose files, names,
erasure, backups, `matrixTest`). Open is the check at the end with kpui's messenger, push
included.

- **Homeserver: Tuwunel** (Rust, one binary, an embedded database), in
  `deploy/compose.matrix.yaml`, configured in `deploy/matrix/`. Synapse stays the fallback if a
  feature the app needs is missing (Simplified Sliding Sync, the admin API); the check below
  says so.
- **Federation off**: no federation listener, no `/.well-known/matrix/server`, a server name
  the operator chooses once (it can never change), so nothing leaves the installation (D4 to change that).
- **One account**: kpui-backend gets an OpenID Connect provider (authorization code with
  PKCE, discovery, a signing key rotated by the server), and Tuwunel signs users in through it.
  Accounts that sign up in kpui-backend can chat; deactivating one there deactivates the Matrix
  account with erasure. Registration on the homeserver itself is closed.
- **Push**: the homeserver's pushes go to B10's ntfy, which serves as the Matrix push gateway
  for UnifiedPush; without B10, kpui's messenger keeps its foreground sync.
- **Tests**: `./gradlew :server:matrixTest` starts the homeserver as it is deployed, signs in two
  people through the OIDC provider, sends a message between them over Matrix's HTTP API (no
  client library, so no new dependency) and erases one; not part of `verify`. kpui's messenger
  module runs its integration tests against the same Compose files.
- **Backups and erasure**: `deploy/backup.sh` covers the homeserver's database and media;
  account export (B5) names the Matrix id and points to Matrix's own key export in the app, since the server cannot read
  encrypted rooms.
- Check: kpui's messenger signs in on the desktop and on the phone with the same account as
  kpui Notes, writes between `alice` and `bob` in an encrypted room, and nothing reaches another
  server (the test of B5 extended to the homeserver's container).

### B16 · A hosted server in the EU

The server for people who do not host their own, as kpui's MESSENGER-ROADMAP C12 describes for
Matrix (its homeserver without federation, like B15, until D4 says otherwise): Hetzner in Germany, everything in `deploy/` (OpenTofu, Compose), encrypted off-site
backups with a tested restore, monitoring that stays on the server, legal pages reviewed by
someone who knows the law, registration with limits.
