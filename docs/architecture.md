# Architecture

Short on purpose: what the server is made of, the decisions behind it, and the two designs
every module builds on (authentication and sync). Details belong in the code's KDoc and in
`api/openapi.yaml`.

## Goals and limits

- **Self-hosted first.** One program and one SQLite file serve a family on a small box
  (a Raspberry Pi 4 or the cheapest cloud server). The same program with PostgreSQL and
  S3-compatible storage serves more people. Nothing calls home, nothing needs a third party.
- **Offline-first apps.** The kpui apps keep their data on the device and sync when they can.
  The server is the meeting point of a user's devices and of the people they share with, not
  the place where an app's logic lives.
- **Optional for the apps.** Every app works without an account (kpui's rule X4). Where a
  standard exists (CalDAV, CardDAV, UnifiedPush, Matrix), the apps speak it and any server
  works.
- **Private by design.** The GDPR's principles (`docs/PRIVACY.md`) shape the schema; the
  protocol is ready for end-to-end encryption, so that a later version can keep the server
  from reading content at all.

## Stack

| Part | Choice | Why |
| --- | --- | --- |
| Language | Kotlin on the JVM (21, LTS) | The clients are Kotlin Multiplatform: one language, one serialization library (kotlinx.serialization), the same agents and reviewers. The JVM has mature libraries for everything below (JDBC, Argon2, image decoding, EXIF). |
| HTTP | Ktor 3 (server, Netty engine) | Kotlin-first and small, coroutines throughout, built-in SSE, WebSockets, rate limiting, bearer authentication. Spring Boot would cost a second of start-up and hundreds of MB more for features we do not use. |
| Database | SQLite (default) and PostgreSQL, through plain JDBC with a few helpers (`db/Sql.kt`), Flyway migrations, HikariCP | SQLite makes a family installation one file to back up. PostgreSQL scales writes and is what hosters offer. The queries are portable SQL written out, so no query library is needed to speak both dialects. |
| Blobs | `BlobStore` interface: the file system, or S3 (MinIO, Hetzner Object Storage, Garage) | Metadata in the database, bytes outside it; backups of the two are separate and consistent by content hash. |
| Passwords | Argon2id (Bouncy Castle) | Current recommendation (OWASP, RFC 9106). |
| Images | ImageIO with TwelveMonkeys (JPEG, WebP), metadata-extractor (EXIF) | Pure JVM, no native libraries in the image. HEIC waits for a need. |
| Logs | SLF4J with Logback's JSON encoder | Structured logs without another dependency. |
| Packaging | The server's JARs (about 50 MB) on a `jlink`ed runtime (45 MB) over Debian slim: an image of about 290 MB on disk | Runs where Docker runs; the same distribution runs with any JDK 21 (`./gradlew :server:installDist`). A smaller base or GraalVM native image stay options once size matters. |
| Tests | kotlin.test with JUnit 5, Ktor's `testApplication`, Testcontainers for PostgreSQL, an OpenAPI response validator | Every test runs on both databases; every response is checked against the contract. |

Go or Rust would use less memory, but the clients, the people and the agents working on them
are Kotlin, and the server's load (a family's notes and photos) does not need it. That trade
was chosen deliberately; it is the first thing to revisit if the server must run on a
512 MB device.

## Modules

```
server ──► notes, files, photos, pim, push, oidc, chat, feedback, privacy   (feature modules: never depend on each other)
             └──► blobs ──► sync ──► auth ──► db, core
```

- `core`: ids and problem details; pagination comes with the first list (B1). Configuration
  (HOCON, a file, `KPUI_*` environment variables) lives in `server`, the only module that
  reads it.
- `db`: the data source per dialect, the migrations, transactions. SQLite runs in WAL mode with
  one writer connection and a pool of readers.
- `auth`: accounts, device sessions, tokens, invites, rate limits.
- `sync`: spaces, entities, push and pull, tombstones, the change feed and its events, and the
  references from entities to blobs (`entity_blobs`), through the `BlobLinks` interface that
  `blobs` implements.
- `blobs`: the `BlobStore` (file system or S3), uploads, downloads, quotas, and what happens to
  blobs nothing refers to.
- Feature modules define collections and their own server-side work (thumbnails, reminders as
  push, DAV) on top of `sync` and `blobs`.
- `server`: reads the configuration, runs the migrations, installs the modules' routes, serves
  `/healthz` and `/readyz`.

## API

- REST over HTTPS with JSON, described in `api/openapi.yaml` (OpenAPI 3.1), versioned in the
  path: `/api/v1/...`. The contract is the source; tests validate responses against it, and the
  kpui client is generated from a copy of it (see the workspace's `AGENTS.md`).
- Ids are UUIDv7 strings; times are RFC 3339 in UTC; JSON fields are `snake_case`.
- Errors are `application/problem+json` (RFC 9457) with a stable machine-readable `code`.
- Lists page with an opaque `cursor` and a `limit` (default 100, at most 500); the response
  carries `next_cursor` when there is more.
- Change notifications are Server-Sent Events (`/api/v1/events`); WebSockets only where a
  module needs both directions at low latency.
- Requests carry a `User-Agent` of the form `kpui-<app>/<version> (<platform>)` and nothing
  else that identifies the device. The server neither stores nor logs it.

### Versions

Apps and servers are updated apart from each other. The apps come from F-Droid or the project's
own repository when the phone gets to it; a server at home is updated when its owner gets to it.

- **Both say what they speak.** The header `Kpui-Contract` carries the version of
  `api/openapi.yaml` an app was built against, and in every answer the one the server serves
  (`server/ContractVersions.kt`). A change to the contract raises `info.version`, and
  `ContractVersion.CURRENT` with it; a test compares the two.
- **Changes only add**, so an older app is served without anybody thinking of it.
- **Something has to go:** first the contract marks it `deprecated` and the apps stop using it.
  `ContractVersion.OLDEST` rises to the version that marked it, and the thing goes, only in a
  release of the server at least six months after the apps that no longer need it. The changelog
  says so. Apps older than that get a 426 (`client.outdated`), keep their data and say that they
  need an update.
- **What stays open to every app**, however old: exporting and erasing the account, signing out,
  listing and removing devices, the feedback form, and renewing the tokens these need.
- **The server is the older one:** the app compares the header with what it needs, and says that
  the server needs an update instead of failing on a collection the server does not know.

## Authentication and devices

- **Accounts** have a username (kept in small letters, so that `Anna` and `anna` are one account), a display name, an Argon2id password hash and a role (`admin`
  or `member`). No e-mail address is needed. The first account comes from a one-time setup
  token printed at the first start (or `kpui-backend admin create-user`); others join with an
  invite token an admin makes (`createInvite`, or `admin invite` on the server). So a family installation needs no mail server and keeps no
  addresses.
- **A device session per device.** Signing in names the device (`Pixel 8`, `Laptop`) and its
  platform and returns an access token (1 hour) and a refresh token (90 days, renewed with
  each use). Both are random 256-bit values; the database keeps only their SHA-256. Every
  refresh rotates the refresh token; presenting an old one again revokes the whole session,
  since that means it was copied.
- **Opaque tokens, not JWTs.** Removing a device must log it out at once, and a self-hosted
  server should not have a signing key to manage. A token lookup is one indexed read, cached
  for a few seconds.
- **Devices** are listed with their name, platform, when they were added and the day they were
  last seen; any device can revoke another (`DELETE /api/v1/devices/{id}`).
- **Rate limits** (`auth/RateLimits.kt`): sign-in per username and per client address,
  registration and refresh per client address, each with growing delays after a few free
  failures; the sync routes per session. An attempt counts from its beginning, not only once it
  has failed, so attempts sent at the same moment are limited like ones sent one after the other.
  An IPv6 address counts by its first 64 bits, the network of one customer. Addresses are kept in
  memory for the window only,
  never stored or logged. Behind a reverse proxy, `kpui.http.trust-forwarded-headers` makes the
  limits use the address the proxy appends to `X-Forwarded-For`.
- **The first account** comes from a setup token that the server prints at every start while
  no account exists (valid a day, replaced at the next start), or from
  `kpui-backend admin create-user`.
- **Adding a device by QR code (B11):** a signed-in device asks for a code
  (`POST /api/v1/devices/link`) and shows it with the server's address as a QR code; the new
  device trades it for a session of the same account (`POST /api/v1/auth/link`). A code is 256
  random bits stored as a hash, used once, valid two minutes, and only while the device that
  showed it is signed in; a new code replaces that device's earlier one. Wrong codes count
  against the client address like failed sign-ins.
- **API tokens (B11)** for scripts: made by a device with the password again, named, with
  scopes (`sync:read`, `sync:write`, `contacts:read`, `contacts:write`) and an expiry of at most a year, at most 50 per account.
  A token is a row of `sessions` of kind `token`, so that what refers to sessions (mutation
  results, the device that changed an entity) works for scripts, and revoking, retention and
  erasure need nothing new. Routes say which tokens they take (`TokenAccess`): reading data
  needs `sync:read`, changing it `sync:write`, reading the account any token; everything that
  manages the account, its devices and tokens, push, export, erasure and managing spaces needs
  a device (403 `auth.scope_missing`). Tokens start with `kpui_pat_` so that secret scanners
  can tell them.
- **TOTP (B11)** as a second factor for signing in with a password (RFC 6238: SHA-1, six
  digits, 30 seconds, one step of slack either side). Set up with the password again and
  turned on by the first code; ten recovery codes (80 random bits each, stored as hashes,
  each good once) come with it. Each code is good once: the step of the last one used is
  kept, and the update that spends it is conditional, so that two sign-ins with one code
  cannot both pass. The sign-in asks for the code (`auth.totp_required`) only after the
  password was right, and asking is not counted as a failure; wrong codes are. The secret is
  stored as it is, since checking a code needs it, and is never shown again or exported.
  Adding a device by QR code needs no code: the device that shows it passed TOTP already.
- **Passkeys (B11)** (WebAuthn Level 3) as a second way to sign in; passwords stay, because
  phones without Google's services may have no passkey provider. The relying party id is the
  server's domain (`kpui.passkeys.rp-id`); without one, passkeys are off. A device adds a
  passkey with the password again; it is discoverable and verifies the user, so signing in
  needs no username and no TOTP code (it is something the user has, unlocked by something
  they know or are). Each ceremony is two requests: options with a challenge (256 random bits,
  in memory, good once, five minutes; at most 10,000 open, and the sign-in options limited per
  client address), and the authenticator's answer in WebAuthn's own JSON, which the app passes
  between the server and the platform untouched. The server checks the client data (type,
  challenge, an allowed origin, not cross-origin), the authenticator data (the domain's hash,
  user present and verified, consistent backup flags), the credential's COSE key (EdDSA,
  ES256 on a point of P-256, RS256 of 2048 bits or more) and the signature, with a small CBOR
  reader of its own (`auth/Cbor.kt`, `auth/WebAuthn.kt`) instead of a library. Attestation is
  not asked for and not checked: the server keeps no list of trusted authenticators. A
  signature counter that does not grow (unless it stays 0, as synced passkeys keep it) means a
  copy of the authenticator, and the sign-in fails; the counter is spent with a conditional
  update. The user handle is the account's id. Android apps use a domain's passkeys only if
  its `/.well-known/assetlinks.json` names them, which the server serves from
  `kpui.passkeys.android-apps`; their origins (`android:apk-key-hash:...`) are then allowed.

## Sync

One engine for every kind of data the apps keep offline. A module only defines a
*collection*: its name, the JSON schema of its payload, and limits.

### Data model

- A **space** holds data and has members. Every account has a personal space; shared spaces
  (a family's shopping list, a shared album) are described in "Shared spaces" below. Access
  is decided per space.
- An **entity** is one item of a collection in a space: `id` (UUIDv7, made by the client, so
  it can be created offline), `collection`, `rev`, `deleted`, `payload`, `payload_format`
  (`json` or `e2ee-v1`), `key_id` (for encrypted payloads), `updated_at`, the device that
  changed it last, and `blob_refs`: the blobs of its space it refers to (see "Blobs").
- Every space has a **sequence**: a counter that grows by one with every change in it. A
  change stores the new value as the entity's `seq`, and the entity's `rev` is that same
  number. So `rev` says which version an entity is, and `seq` orders all changes of a space.
  The counter is taken in the writing transaction (SQLite's single writer; on PostgreSQL an
  `UPDATE ... RETURNING` on the space's row), so it has no gaps visible to readers.

### Pulling changes

`GET /api/v1/sync/changes?token=...&collections=notes,tasks&limit=500`

- The **sync token** is opaque to clients. Inside it is a version, the server's `epoch` and,
  per space the account can read, the last `seq` the client has. Without a token the client
  gets everything (a first sync).
- The answer lists the entities whose `seq` is above the token's, in `seq` order per space, at
  most `limit`, with the new token and `has_more`. A client repeats until `has_more` is false.
- An entity appears once per pull with its latest state, however often it changed: the client
  wants the result, not the history.
- `reset: true` tells the client its token can no longer be served: the server was restored
  from a backup (its `epoch` changed), tombstones newer than the token were purged, the client
  asks for other collections than the token was made for, or the token cannot be read. The
  client then takes a full snapshot and drops local entities that are not in it, except
  changes it has not pushed yet. After a restore (`restored: true`, another `epoch`) it drops
  nothing: what is missing was lost, so it goes up again under the same ids, and the rest is
  merged by `field_clock`, as revisions are used twice then. A client pulls before it pushes, or
  a pending change with such a revision could overwrite another one unseen. A first sync and a snapshot leave tombstones out.
- The token also remembers each space's `purged_seq` as it was, so that only a purge *after*
  the token resets it; a position below an older purge is the middle of a snapshot.
- The space's sequence is read before its entities, and only entities up to it are returned:
  a change committed during the pull has a higher `rev` and comes with the next one.

### Pushing changes

`POST /api/v1/sync/push` with a list of mutations, each `{mutation_id, space_id, collection,
id, op: put|delete, base_rev, payload, payload_format, key_id, blob_refs}`.

- Mutations are applied in order, each atomically on its own; the answer has one result per
  mutation: `applied` (with the new `rev`), `conflict` (with the entity as the server has it),
  or `rejected` (with a problem: too large, no access, invalid payload).
- **Idempotent:** `mutation_id` is a UUID the device makes once per change. The server
  remembers results per device for 30 days, so a retry after a lost answer returns the first
  result instead of applying twice. The device's offline queue can always simply resend.
- **Optimistic concurrency:** `base_rev` is the `rev` the device's change was made on (`null`
  for a new entity). If the server's `rev` is different, the result is `conflict`. Conflicts are
  not remembered, so a retry is judged again. If the base no longer exists on the server (a
  purged tombstone), the change applies: there is nothing left to lose. Deleting a tombstone
  again is `applied` without a new revision.
- Malformed mutations (ids that are not UUIDs, an unknown `op`) fail the whole push with 400
  before anything is applied; they are bugs, not conflicts. The body of a push may have up to
  16 MiB. It is checked and measured as text (`sync/PushBody.kt`), and each payload becomes a tree
  only when its mutation is applied, since a tree takes up to forty times the memory of its text;
  a payload over its collection's limit never does.

### Conflicts

The server never merges payloads, because it may not be able to read them. On `conflict` the
client merges its change with the server's version and pushes again with the new `base_rev`.
Each collection documents its merge rule, implemented once in the shared client:

- Fields that change independently (a task's title, due date, done): per-field
  last-writer-wins, using a hybrid logical clock that the client stores per field inside the
  payload.
- Text (a note's body): a three-way merge against the common base the client kept; if it
  cannot merge cleanly, both versions are kept (the note gets a conflict copy) and nothing is
  lost.
- A client that wants plain last-writer-wins for a collection sends `base_rev: "*"`: the change
  wins over whatever is there.

Revisions and the space's order replace vector clocks: the server is the single place where
changes are ordered, so one number per entity says enough, and devices never need to know of
each other.

### Deleting

- Deleting makes a **tombstone**: `deleted: true`, the payload removed, a new `rev`. It travels
  through pull like any change, so every device removes the item.
- A user-visible trash (notes, files) is not a tombstone: it is a field in the payload
  (`trashed_at`), so a trashed item can come back on every device. Emptying the trash deletes.
- Tombstones are purged after 180 days (configurable). The space remembers the highest `seq`
  purged; a token below it gets `reset: true`.
- Erasure of an account (GDPR, `DELETE /api/v1/account`) removes its entities and blobs at once,
  without tombstones; its devices are signed out.

### Notifications

- `GET /api/v1/events` is a Server-Sent Events stream for an open app: `changed` events name a
  space and its new `seq`, nothing else. The client pulls. A comment line every 25 seconds keeps
  proxies from closing it.
- An app in the background on Android gets the same content-free message through UnifiedPush
  (B10): the device registers its endpoint with the server, and the server posts to it when a
  space the device reads changes and the device has no open stream. On Linux the stream itself
  is enough.
- Messages never carry content, so neither the push distributor nor a log ever sees it.
- A device names its push server itself, so the server sets the limits of the whole exchange: 15
  seconds and 64 KiB of answer. No thread waits for it, and the name look-ups have threads of
  their own (`push/PushSender.kt`).

### Shared spaces

A shared space (B7, `sync/Spaces.kt`) has exactly one **owner** and up to 50 members in all;
**editors** write, **viewers** only read (pull, download blobs). The owner renames and deletes
the space, invites, and changes roles. Making another member the owner hands the space over,
and the old owner becomes an editor; the owner cannot leave or step down otherwise, so that a
space always has one. Any other member may leave, and the owner may remove members. What a
member wrote stays in the space when the member goes: items belong to the space, not to who
wrote them. A personal space is never shared, left or deleted.

- **Invitations** are tokens of 32 random bytes that the owner passes on (a link, a QR code),
  stored only as a SHA-256 hash, used once, valid 7 days, for the role `editor` or `viewer`.
  There is no lookup of other accounts by name, so the server never tells anyone who else
  has an account. Members see each other's username and display name.
- **Sync needs nothing more.** A pull reads every space the account is a member of; a space it
  joined is pulled from its first change on (the space is new to the client, so its cursor
  starts at 0), and one it left is no longer pulled. Deleting a space removes its entities,
  references, blobs' rows, memberships and invitations in one transaction (foreign keys with
  cascades), then its blobs from the store. The same transaction notes the space in
  `erased_spaces`, and the note goes once the store has deleted the bytes: a store that does not
  answer, a server that stops in between or an upload that is just ending leaves the note, and
  the retention job works it off. Erasing an account deletes its spaces the same way.
- **Events.** Every membership change (joining, leaving, removal, a new role, renaming,
  deletion) sends `event: spaces` with the space's id on the events streams of the accounts it
  concerns, which list their spaces again. The stream also reads the account's spaces again
  at each heartbeat, in case it missed one while reconnecting.
- **Erasure.** When an account is erased, each space it owned with other members passes to
  the member who has been in it longest, editors before viewers; spaces where it was alone go
  with it.

### End-to-end encryption (B12)

The protocol carries everything it needs: `payload_format`, `key_id`, opaque payloads, no
server-side merging, no feature of sync, sharing, export or erasure that reads content. B12
adds the keys (`sync/Keys.kt`), and the server never holds a secret:

- **Device keys.** Each device makes an X25519 key pair (to receive space keys) and an Ed25519
  pair (to sign) and sets the public halves once. New keys mean a new device: envelopes were
  made for the old ones.
- **Space keys.** A space key is made on the owner's device and wrapped for every recipient:
  each signed-in device of each member that set keys, and each member's recovery key. The
  server stores the envelopes and hands each device its own. Adding a key makes it current
  and the space encrypted; from then on a put must be `e2ee-v1` under a key the space has.
  Old keys stay, so older entities stay readable. Encryption cannot be turned off again;
  entities written before stay plaintext until a device writes them again.
- **New devices and members** get the current key from any device that holds it: it wraps
  the key for recipients that have no envelope yet. A device checks the new recipient's keys
  before it wraps (device verification, below); the server only offers the list.
- **Device verification.** The list of recipients comes from the server, and a server that
  added a key of its own to it would be handed the space key. So a device wraps only for keys
  that someone it trusts vouches for. A device that checked another one's keys (the user
  compared a code on both screens, or scanned a QR code) signs them with its Ed25519 key and
  stores the signature (`POST /api/v1/keys/signatures`, table `key_signatures`); the key state
  lists, per recipient, the signatures of the space's other recipients. The signed bytes are
  fixed by the contract (the tag's description): a first line `kpui-key-signature-v1`, the
  subject's kind, its id, its account's id and its two keys, so that keys cannot be passed off
  as another device's or another account's. A recovery key may carry a signing key of its
  own, made from the same secret: a device vouches for the recovery key, and a new device on
  which the user enters the secret signs itself with it, which the account's other devices
  accept without the user walking to each. Trust is the devices' matter: each checks the
  signatures itself and follows them from a key it trusts (its own, the recovery key's, one
  the user compared). The server verifies a signature only to keep rubbish out of the list
  (the JDK's Ed25519, no new dependency), shows a member only signers of the same space, and
  shows nothing a signed-out device signed. Signatures go with the keys they are about or
  were made with: when a session is purged, a recovery key replaced, an account erased, or
  two accounts share no space any more.
- **Rotation.** When a recipient that holds the current key is gone (a device signed out, a
  member left, was removed or erased), the key state says `rotation_needed`; the owner's device
  makes a new key for the remaining recipients, and the gone ones' envelopes are dropped.
  Who left can still read what was written before, which is the nature of any key they held.
- **Recovery.** The user writes down a recovery secret; its public half is a recipient like a
  device. A new device with no other device at hand opens the recovery envelopes with the
  secret and wraps the keys for itself.
- **Several devices at once.** Every device that holds a key hears of a new recipient at the
  same moment and wraps for it; the first envelope stays and the others are told they added
  nothing. The same holds for a device setting its keys twice, two rotations to one key id and
  two recovery keys set at once: each is one statement that inserts or does nothing, so that
  PostgreSQL's concurrent transactions answer as SQLite's single writer does.
- **Export.** The export holds the account's public keys and every envelope made for its
  devices and its recovery key (`encryption-keys.json`). With the written-down recovery secret
  the ciphertext of its spaces in the same export can be opened without the server, which is
  what makes the export of an encrypted space portable.
- Content work moves to the clients in an encrypted space: thumbnails, EXIF and search are done
  on the device. `analyzePhoto` answers `photos.unsupported` there before it reads the blob, so
  that a picture a client stored in plaintext by mistake is not read either. D2 (a server-side
  search index for plaintext spaces) stays open; the server keeps no index today.

The server then sees who syncs which space when, which devices hold which key, and how large
things are; that is stated in the privacy page.

## Blobs, files and photos (phase 2)

- Bytes live in the `BlobStore` (`blobs/`): files under the data directory, or an S3 bucket
  (Hetzner Object Storage, Garage, SeaweedFS, AWS), spoken to with the JDK's HTTP client and
  Signature Version 4 rather than an SDK. The database knows which blobs exist (`blobs`); the
  store only holds bytes.
- A blob is named by the SHA-256 of its stored bytes, which the server checks when the upload
  ends. Deduplication stays within a space, because deduplicating across accounts would tell
  one user whether another has a file. An encrypted blob is named by the hash of its
  ciphertext; with deterministic encryption under the space's key (B12) the same file still
  gives the same name within the space and nothing outside it.
- Uploads are resumable in the style of tus 1.0: `POST .../uploads` announces hash and size
  (and answers "complete" if the space has the blob), `PATCH` appends at `Upload-Offset` (64
  MiB at most per request), `GET` tells the offset after a lost connection, and the last byte
  triggers the hash check. Bytes in progress are a file whose length is the offset, so a chunk
  cut off midway keeps what arrived. A request that brings no bytes for a minute is ended the
  same way; until then it holds neither a thread nor a lock. Downloads support one range and are cached forever by
  their `ETag`, the hash.
- Entities refer to blobs in `blob_refs`, outside the payload, so the server knows references
  even when it cannot read payloads. A push naming a blob the space does not have is rejected
  with `sync.blob_missing` and not remembered: the client uploads first, or retries the same
  mutation after the upload. The engine keeps the references in `entity_blobs` within the
  push's transaction; a foreign key from there to `blobs` makes a push that races the deletion
  of its blob fail instead of pointing at nothing.
- A blob nothing refers to (a fresh upload, or the last reference gone) is deleted by the
  retention job after a grace period (7 days), so that a device can push the entity after the
  upload and an undone deletion keeps the file. Uploads idle for 24 hours are dropped.
- Quotas count the blobs and the announced uploads of the spaces an account owns.
- Files and photos are collections whose entities refer to blobs. Thumbnails are blobs too:
  made by the phone (which can decode what its camera writes) and uploaded, or made by the
  server for plaintext uploads from elsewhere.

### Files (B8)

- Two collections of the `files` module: `folders` (name, parent, `trashed_at`) and `files`
  (name, folder, the content as a blob's SHA-256 and size, media type, `trashed_at`, and up to
  50 `versions`). The entity's `blob_refs` list the content and every version, so a version
  keeps its bytes for as long as it is listed, and a blob no file lists any more is collected
  a week later like any other.
- The tree, moving, renaming, the trash (30 days) and versions (30 days, 50 at most) are the
  clients' rules, written in the contract's descriptions of `FilePayload` and
  `FolderPayload`; the server stores the payloads and checks their schema, nothing more. That
  keeps the same collections working when payloads are ciphertext (B12), where the server could
  not see names, folders or times anyway. Concurrent changes of a file's content do not lose a
  write: the merge keeps one side as the content and the other as a version.
- Moving a folder is one change of its `parent_id`; trashing or deleting one is a change of
  each item in it, so that a device that was offline learns of every item. A folder that two
  offline moves put inside itself is shown at the top until the user moves it.
- **WebDAV, considered and left for later.** A WebDAV view for desktop file managers would
  have to read names and folders and write entities on the clients' behalf, which this server
  avoids (it must work on ciphertext, and the merge rules live in the clients). It fits better
  as a small program on the desktop that syncs like an app and serves WebDAV locally, or as an
  optional module for plaintext spaces once an app needs it.

### Photos (B9)

- Three collections of the `photos` module: `photos` (the picture's or video's blob, its two
  thumbnails, when, with which camera and where it was taken, size, orientation, caption,
  favourite, `trashed_at`), `albums` (name, cover) and `album_photos` (one photo in one album).
  Membership is an entity of its own rather than a list in the album, so that two devices
  adding photos to one album never conflict; its id is a UUIDv5 of album and photo, so the
  same photo added twice is the same entity.
- **Backup** is the phone's work: it hashes each new picture of the camera folder, skips those
  a `photos` entity of the space names (deduplication by hash, within the space as for every
  blob), uploads the rest resumably (B6), on Wi-Fi only if the user chose so, then pushes the
  entity. It makes the thumbnails (about 400 and 1600 pixels on the longer side) and reads
  EXIF itself, since it decodes what its camera writes (HEIC, videos); so does every client
  of an encrypted space (B12).
- **The server's analysis** (`analyzePhoto`) is for plaintext uploads from clients that cannot
  decode pictures. It reads JPEG, PNG, GIF, BMP and TIFF with the JDK's ImageIO, subsampled
  while decoding so that a large panorama costs tens of megabytes, turns the picture upright
  by its EXIF orientation, scales in halving steps and stores two JPEG thumbnails as blobs of
  the space. It reads EXIF with a small reader of its own (`photos/Exif.kt`: IFD0, Exif and GPS
  IFDs, every read bounds-checked) rather than a library that reads far more than the payload
  keeps. It writes no entity: the client puts the answer into the payload, and thumbnails no
  entity names are collected like any blob.
- **Its memory is bounded**, since any member can ask for it and a family's server is small.
  The picture is read from the store's file (from S3, a copy beside the uploads), never loaded
  into the heap, and the reader takes a few lines at a time whatever the picture's size: two
  200-megapixel photos at once stay under 400 MB of resident memory with a 256 MB heap. What
  cannot be read that way is refused with `photos.too_large` before decoding: a progressive
  JPEG above 36 megapixels (libjpeg holds every coefficient of it outside the heap, 3 to 6
  bytes a pixel: a file of 1.5 MB claiming 250 megapixels took 750 MB), a TIFF whose strips
  or tiles decode to more than 64 MiB each, and anything above 256 MiB or 250 megapixels. A
  JPEG whose frame the server cannot find counts as progressive. Only the five formats are
  read; ImageIO's WBMP reader, which has no signature to go by, is left out. A BMP or TIFF that
  wraps a JPEG or PNG is not read (`photos.unsupported`): ImageIO would decode the inner picture,
  whose size and kind the outer file does not tell. At most two
  pictures decode at once. The limits are settings (`kpui.photos`, `KPUI_PHOTOS_*`).
- **Places** are personal data. They stay in the user's space; a copy in a shared album leaves
  the place out of the payload and is made from a file whose EXIF place was removed, unless the
  user keeps it. Thumbnails never carry EXIF.

## Contacts and calendar (phase 3)

Contacts and calendar speak CardDAV and CalDAV (RFC 6352, RFC 4791), so DAVx⁵, Thunderbird,
GNOME and the kpui apps all work, and kpui's apps also work with Nextcloud or an EU provider.
The server implements DAV itself on top of its store (D3 in the roadmap), in the module `pim`:
contacts (B13) and the calendar (B14). What follows is said of contacts and holds for calendars
too, whose own parts come after it.

- **One store, two ways in.** An address book and a contact are entities of the collections
  `address_books` and `contacts`. kpui's apps sync them like notes; everyone else uses CardDAV,
  whose every change goes through the same `SyncEngine.push`. So sharing, roles, conflicts, the
  events stream, push, export and erasure hold for both without code of their own.
- **A contact is its vCard**, version 3.0, as text and exactly as it was written. Mapping it to
  fields would lose whatever this server or an app does not know. The server reads only what
  the protocol needs: the `UID`, and the properties a client filters by.
- **Finding things by address.** A CardDAV client picks the last part of a contact's address.
  It is in the payload (`resource_name`), and `dav_resources` indexes it with the address book
  and the `UID`. A collection's `EntityIndex` writes that in the push's transaction, so the
  index holds for the apps' changes too, and listing an address book reads no vCards. A
  tombstone has no payload, so `dav_removed` remembers which address went from which address
  book, and at which revision, until the tombstones of the space are purged.
- **ETags and sync tokens** come from revisions. A contact's ETag is its `rev`, and `If-Match`
  becomes the push's `base_rev`, checked again in its transaction. The sync token (RFC 6578) is
  the epoch and the address book's last change, not the space's: otherwise each edited note
  would make every phone ask for contacts. A token from before a restore or a purge is refused
  (`valid-sync-token`), and the client starts anew.
- **Signing in** is HTTP Basic, all that most clients have: the username, and as the password
  an API token with `contacts:read` and `contacts:write`, which open nothing else. The
  account's own password is refused: a client would keep it and send it with every request,
  past the second factor.
- **Addresses**: `/dav/addressbooks/<account>/<address book>/<contact>`. Address books of all
  the account's spaces are listed together. Those of shared spaces are named by their ids, not
  by a name another member chose; a viewer's say that they are read-only.
- **Encrypted spaces have no CardDAV**, since the protocol needs vCards the server can read.
  kpui's apps sync the contacts in them as ciphertext.
- **Left out**: vCard 4.0 (a client is told what is taken, and every one speaks 3.0), `COPY`,
  `MOVE` and locks, which address book clients do not need, and the directory of other users.

### The calendar (B14)

- **An item is its iCalendar text** in `calendar_items`: one event or task, a series with its
  changed occurrences and its time zones being one. `calendars` holds what is about the whole
  calendar: name, colour, order, time zone, and whether it takes events, tasks or both.
  Addresses are `/dav/calendars/<account>/<calendar>/<item>`, tokens have `calendar:read` and
  `calendar:write`. `DavKind` names what differs from address books; the store and the
  requests are the same code.
- **When an occurrence is** has to be worked out, since clients ask for a week (`time-range`)
  and a series has only its rule. `RecurrenceRule` does all of RFC 5545's rules in local time
  and starts near the week asked for, not at a series' first day years ago; `Occurrences`
  applies the changed, left out and added ones. A rule that asks for too much (every second of a
  year) is given up after 50,000 steps and counts as found, so no text can keep the server busy.
- **Time zones** are those of the JDK where the name is IANA's, also behind a program's prefix;
  Outlook's own names are read from the object's `VTIMEZONE`. A whole day or a time without a
  zone is read in the zone of the query, else of the calendar, else in UTC.
- **Searching reads every item** of a calendar: there is no table of dates to keep true, which
  would have to end somewhere for a series without an end. 5,000 events take about 0.2 s, and
  clients that sync by token never search.
- **Left out**: invitations by the server (RFC 6638; the calendar app sends mail itself, as with
  every plain CalDAV server), journals, attachments kept apart from their event, searching by when
  an alarm rings, and answers with only parts of an event, for which a client gets the whole.
  `calendar-timezone` can be set but is given out by its name only (`calendar-timezone-id`, RFC 7809).

## Chat

Chat is Matrix (roadmap D1, B15), so this server implements none of it. It runs a Tuwunel
homeserver beside itself with federation off, is that homeserver's OpenID Connect provider
(one account for notes, files and chat), and gives it the same push path (ntfy as the Matrix
push gateway). Messages in encrypted rooms are ciphertext on the homeserver; the kpui app
encrypts with Trixnity. The sync engine is not used for chat: Matrix has its own.

### One account (the OpenID Connect provider, B15)

`oidc/` makes this server an OpenID Connect provider for servers of the same installation
that the operator configured as clients (one for now: the homeserver). It is off until the
server knows its own address (`kpui.oidc.issuer`).

- **Authorization code flow only**, with PKCE (`S256`) when the client sends a challenge,
  discovery (`/.well-known/openid-configuration`) and a key set (`/oidc/jwks`). The token and
  userinfo endpoints speak OAuth 2.0 (a form in, `{"error": ...}` out), since their caller
  is the homeserver and not an app of ours.
- **No sign-in page.** A person proves who they are with the device they are signed in on.
  The app starts Matrix's SSO sign-in at the homeserver, is sent to `/oidc/authorize`, calls it
  with its access token, and is told the address to request next (the homeserver's callback
  with the code). That answer is 200 with the address and not a redirect, so that no HTTP
  client follows it by itself and carries the device's token to the homeserver. A third-party
  Matrix client, which would open a browser, cannot sign in this way; a page for it would be
  a new surface (password entry in a browser, CSRF, clickjacking) and is left out until
  someone needs it. API tokens cannot authorize: only a device stands for its person.
- **What the client learns**: the account's id (`sub`), username and display name. The ID
  token is an RS256 JWT, good for five minutes; the access token opens only the userinfo
  endpoint, for the same five minutes; there is no refresh token, the homeserver keeps its own
  session. A code is good once, for a minute, for the client and redirect URI it was made
  for; using it twice takes back what the first use gave. Codes and access tokens are tied to
  the device session that authorized them and die with it; they live in memory, so a restart
  makes a sign-in under way start over.
- **Keys.** The signing key (RSA, 3072 bits) is made at first use and replaced every 90 days;
  the old one stays in the key set for a day. Keys are in the database (`oidc_keys`), private
  half included, as the push key is: a restored backup is a server the homeserver still trusts.
- The JDK does all of it (RSA, SHA-256, JSON through kotlinx.serialization); no new dependency.

### The homeserver beside the server (B15)

The profile `matrix` of `deploy/compose.yaml` runs Tuwunel with `deploy/matrix/tuwunel.toml`. The apps talk to it
directly; no message passes through this server. `chat/` is what remains to be done here:

- **Where it is.** `GET /api/v1/chat/config` tells the app the homeserver's address, so that
  nobody types one. There is no `/.well-known/matrix/client`: only kpui's own app can sign in.
- **Names.** A Matrix id can never be given to someone else, but a username is free again once
  its account is erased. So the name is not derived from the username each time but given once,
  at the first sign-in, and kept in `chat_names`: the username, or the username with a number if
  an earlier account had it. `preferred_username` in the ID token is this name. The homeserver
  is told to refuse a name that belongs to somebody else (`trusted = false`) and not to make up
  another (`unique_id_fallbacks = false`), so a mistake here can lock someone out of chat but
  never let them in as another person.
- **Erasure without a queue.** Erasing an account must not depend on the homeserver being up,
  and must not be forgotten if this server stops in between. `chat_names.account_id` is set to
  null by the database when the account's row goes, in the same transaction, and a name without
  an account that is not marked erased *is* the note to erase it. A job works those off: right
  after an erasure (`AccountData.accountErased`), at start, and every ten minutes. Every step
  can be repeated. "No such user" counts as done only ten minutes after the name was given,
  since a sign-in may be under way.
- **The rights it needs.** This server is an application service at the homeserver, without an
  address (nothing is sent to it) and with an admin user of its own, `_kpui-backend`; no
  account can have that name, since usernames start with a letter or a digit. It uses the
  Synapse-compatible admin API, which the proxy does not pass on from outside.
- **Tests.** `ChatTest` plays the homeserver. `MatrixTest` (`./gradlew :server:matrixTest`, a job
  of its own in CI) runs the deployed image with the deployed configuration: two people sign in,
  talk, one is erased. The smoke test does the same through Compose, with backup and restore.

## Feedback

The apps' feedback form is for people without a GitHub account (kpui's
`docs/USER-FEEDBACK.md`, which is the contract between the apps and this). `feedback/` takes a
report at `POST /api/v1/feedback` and makes it an issue in the project's repository, with a
token only the server has, so that no app carries one. Only the project's own server runs it
(`kpui.feedback.github-repository`); everywhere else the route answers 404 and the apps send
mail.

- **Open to anyone, so narrow.** No sign-in: the senders have no account. One client address
  sends a few reports an hour and everyone together not many more (counted in memory, the
  address never stored or logged); fields and lengths are checked. A report
  mentions, and so notifies, nobody under the project's name, and refers to no issue, pull
  request or commit, where GitHub would write that the project mentioned it: a zero-width space
  breaks `@name`, `#1` and `GH-1`, addresses on github.com go through `redirect.github.com`, and
  Markdown links, HTML and entities, which could hide one of these, stay plain text.
- **The address a sender leaves** to be answered at stays out of the public issue. It is kept
  beside the issue's number (`feedback_contacts`), read by the operator with
  `kpui-backend admin feedback-contacts`, deleted with `admin feedback-forget` or by the
  retention job after 90 days.
- **Nothing is queued.** When GitHub does not take the report the answer is 502 and the app
  offers its other ways; the server keeps no report it could not pass on.
- **One outgoing request** per report, to the API the operator configured, with the JDK's
  HTTP client, redirects not followed. A page of another origin may post (the apps also run in
  a browser): the route sets `Access-Control-Allow-Origin: *`, which is safe because nothing
  here goes by cookies.

## Operations

- `/healthz` (the process lives) and `/readyz` (the database and the blob store answer), both
  without authentication and without details.
- Logs are JSON lines: time, level, request id, route template, status, duration, account id.
  Never bodies, tokens, passwords or full IP addresses.
- The live view (`server/LiveView.kt`, off by default): `/live`, a page of static files in the
  program, and two routes for admins, the server's state and a stream of the requests answered
  (from a ring of 200 in memory, fed by the same plugin as the log). For everything else the page
  is an ordinary client: it signs in as a device, pulls changes and listens to the events stream,
  so an admin sees there only what the own account may read. Its Content-Security-Policy allows
  nothing but its own files, and what people wrote enters it as text only.
- Backups: SQLite with its online backup (`VACUUM INTO`), PostgreSQL with `pg_dump`, then the
  blobs (content-addressed, so a copy taken after the database dump is consistent with it).
  A restore changes the server's `epoch`, so that every client resyncs. Encrypted off-site
  copies with restic are described in the deployment guide (`docs/DEPLOYMENT.md`); the scripts
  are `deploy/backup.sh` and `deploy/restore.sh`, and the smoke test runs both.
- A server that nobody administers backs itself up (`server/Backups.kt`, `kpui.backups`): a folder a
  day with the database, hard links to the blobs, and the home network's certificate, also before
  a migration of the schema and when an admin asks for one (`makeBackup`). `scripts/laptop.sh restore` puts one back.
- Retention: a job in the server (`privacy/Retention.kt`) runs at start and then daily and
  removes tombstones, remembered mutation results, and ended sessions and invites past their
  periods (`kpui.retention`).
- TLS ends at a reverse proxy (the profile `caddy` of `deploy/compose.yaml`). The exception is the port
  for the own network (`server/HomeNetwork.kt`, off by default), for a computer without a domain,
  where no authority issues a certificate: the server signs one itself (EC P-256, written with the
  JDK alone) and keeps it in `home-network.p12` in the data directory, readable by its owner. An app
  that meets it shows the first 80 bits of its SHA-256 as a code; the user compares it with the one
  in the live view, and the app then accepts this certificate and no other, whatever address the
  server has. It is trust on first use with something to compare. The live view answers 404 there,
  and the server refuses to start with the port and `trust-forwarded-headers` both on, as the port
  is reached without a proxy. While the port is on, `server/ServiceDiscovery.kt` answers searches
  for `_kpui._tcp` (DNS-SD over multicast DNS) with the port and the code. Anybody could answer
  so: an app takes from it only where to look, and the certificate decides.
