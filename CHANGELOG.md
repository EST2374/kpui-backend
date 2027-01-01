# Changelog

All notable changes to kpui-backend. The API contract's version (`info.version` in
`api/openapi.yaml`) follows semantic versioning; the server's releases are tagged
`server-vX.Y.Z` (`docs/RELEASING.md`).

## Unreleased

- A large push takes a fraction of the memory: its changes are read one after the other, and one that
  is over the size limit of its collection is refused without being read. A change with a long list
  of wrong values is answered with the first 100 of them.
- Releases: a tag `server-v<version>` publishes the image for amd64 and arm64 to
  `ghcr.io/est2374/kpui-backend`, signed and with a list of what is in it, once the smoke test has
  passed on both, and a GitHub Release that names the contract versions it serves
  (`docs/RELEASING.md`).
- The files and photos of an erased account or a deleted space also leave the blob store when it does
  not answer at that moment, the server stops in between, or an upload ends just then: the server
  notes what is left and deletes it with the daily retention job. Before, they stayed in the store.
- A server is set up with one command: `kpui-backend setup`, run from the image, asks for the domain
  and the parts, checks DNS and the ports, and writes the Compose file and `.env` with every secret
  generated. `kpui-backend admin first-account` then waits until the server is reachable and shows
  what the app needs for the admin's account, as a QR code too (`docs/DEPLOYMENT.md`, "First start").
- The server's picture analysis no longer reads a BMP that holds a JPEG or PNG, or a TIFF compressed
  as JPEG; it answers `photos.unsupported`, and the app makes the thumbnails. So the limits on a
  picture's size hold for everything the server decodes.
- One Compose file instead of seven: `COMPOSE_PROFILES` in `.env` says what runs beside the server
  (`caddy`, `postgres`, `s3`, `ntfy`, `matrix`), and the server takes all its settings from `.env`.
  **To move an installation over:** the volumes keep their names, so stop it, let `setup` write the
  files into an empty directory with the same parts, and put the old values into the new `.env`:
  `KPUI_DB_PASSWORD` and `KPUI_S3_SECRET_KEY` as they were, `KPUI_MATRIX_SERVER_NAME` as
  `KPUI_CHAT_SERVER_NAME`, `KPUI_MATRIX_SECRET` as `KPUI_OIDC_CLIENT_SECRET` and `KPUI_MATRIX_TOKEN`
  as `KPUI_CHAT_TOKEN`. `backup.sh` and `restore.sh` take no list of Compose files any more, and a
  backup holds `.env`.
- Caddy's log no longer names clients: for each request it could not pass on, for example while the
  server restarts for an update, it wrote the address, the URL and the app. It still says that the
  server could not be reached, when and why. An installation made before gets this with the new
  `Caddyfile`, which lies in `deploy/`, and `docker compose restart caddy`.
- Behind a proxy that adds the client's address as an `X-Forwarded-For` line of its own (HAProxy does),
  the limits by address count that address and not one the client sent.
- A push server that does not end its answer holds nothing up any more: sending a message ends after
  15 seconds or 64 KiB of answer, whichever comes first, counts as failed and is tried again later.
- That the server is ready is no longer logged each time somebody asks (`/readyz`); that it is not, is.
- Of a token refresh the server keeps the day and no longer the exact time, as `docs/PRIVACY.md`
  promises for when a device was last seen; an update rounds what is stored already.
- `admin reset-password` says how many devices, API tokens and passkeys can still use the account, so
  that nobody takes a new password for enough after the old one was stolen.
- An upload that stops sending ends after a minute with 400 `request.invalid` and keeps what arrived,
  and holds up neither other uploads nor anything else while it waits. The database has threads of
  its own, so work that waits for files, S3 or other servers never keeps a request from it.
- A request without a body, or with one that is not JSON by its `Content-Type`, is answered with
  400 `request.invalid` like every other malformed request. It was a 500 "Internal error" with a
  stack trace in the log, also for a caller who is not signed in.
- One invitation to a shared space lets one account in also when several use it in the same moment, and
  a space keeps exactly one owner when it is handed over twice at once, or handed to somebody who is
  just leaving. When two members erase their accounts at once, a space only they had is deleted with
  them (all PostgreSQL only).
- A name with a NUL character in it (a username, a device, a space, a token) is answered with 400
  `request.invalid`, on both databases. On PostgreSQL it was a 500 "Internal error" with a stack
  trace in the log. The log no longer has PostgreSQL's detail of a failure, which quotes the row.
- "Back up now" in the live view backs the server up at once, for example before an update or before
  tidying up, and says when that failed. Contract 0.25.0: `makeBackup`, the code
  `server.backup_failed`.
- The limits by address (signing in, invites, passkeys, feedback) count an IPv6 address by its first
  64 bits, the network of one customer, so that changing the address within it starts nothing over.
  Everybody in one household shares a limit, as with IPv4.
- Admins see the invites nobody used yet and withdraw one that went to the wrong person: in the live
  view, and in the apps. Contract 0.24.0: `listInvites`, `withdrawInvite`, `Invite.id`.
- The export of an account has what was missing in it: uploads in progress (`uploads.json`), the
  addresses of contacts and calendar items for other apps (`dav-addresses.json`), when the account
  joined each space and when that was made, when each device's session expires and on which days it
  refreshed its tokens, open codes for adding a device, and when TOTP was set up and last used. A
  file that the store has lost is listed as missing; before, no export could be made any more.
- The limits on failed sign-ins, registrations, device links and password confirmations hold also for
  requests sent at the same moment: an attempt counts from its beginning, and once the free failures
  are used up the attempts of an account or an address are checked one at a time.
- One invite makes one account also when two people use it in the same moment (PostgreSQL only).
- An app that goes away while it listens or downloads is no error in the log any more; its request
  is logged like every other one.
- A report sent with the apps' feedback form can no longer refer to issues, pull requests or commits,
  in the project's repository or anyone else's: GitHub wrote "mentioned this issue" there in the
  project's name. Links to github.com in a report still open.
- `backup.sh` no longer leaves out the chat's homeserver, or takes a PostgreSQL installation for a
  SQLite one, when `docker compose` is slow to list the services, and `restore.sh` no longer refuses a
  backup with "the installation has none" then. **Look into your last backups:** with the chat there
  must be a `matrix.tar` in each.
- The server can back itself up every day (`KPUI_BACKUPS=true`; `scripts/laptop.sh` turns it on): the
  database, the files and photos and the certificate, also before an update changes the database.
  The live view shows when the last backup was made. `laptop.sh backup [folder]` makes one at once,
  `laptop.sh restore` puts one back. SQLite with the file store only. Contract 0.23.0:
  `ServerStatus.backups`.
- After a restore a client is told so and can send again what the server lost, instead of deleting
  it on the device: `ChangeBatch.restored`.
- Passwords can be changed: with the present one from any signed-in device, which may sign all
  others out with it, and for a forgotten one on the server's command line with
  `admin reset-password` (`scripts/laptop.sh password <username>`), which can turn a lost
  authenticator app off as well. Contract 0.22.0: `changePassword`.
- `kpui-backend admin ...` prints its answer only, without the log lines of the database around it.
- Apps and servers of different age understand each other: every answer names the contract the
  server serves in the header `Kpui-Contract`, and an app that names its own and is older than
  the server takes gets a 426 with `client.outdated` and `oldest_contract`. Nothing is refused
  yet: every contract since 0.1.0 is served. Whoever cannot update can still export and erase the
  account, sign out and remove devices. Contract 0.21.0.
- Admins make invites without a command line: with the button "Invite someone" in the live view, and
  in the apps. An invite makes one member's account within seven days. Contract 0.20.0:
  `createInvite`.
- The server can be found in the own network: while `kpui.home-network.port` is on, it answers
  searches for `_kpui._tcp` over multicast DNS (UDP port 5353) with its port and its code, so the
  apps need no address and find it again when the router gives it another one. It never speaks
  unasked, and only answers devices in the same network. No new dependency.
- A port for the devices of the own network, without a domain or a proxy: with
  `kpui.home-network.port` (`KPUI_HOME_NETWORK_PORT`; off by default) the server also speaks HTTPS
  there, with a certificate it makes itself and keeps. It has a short code, printed at the start
  and shown in the live view, which the apps ask the user to compare. The live view itself does
  not open there. `scripts/laptop.sh wifi on|off` and two entries of the menu switch it. No new
  dependency. Contract 0.19.0: `ServerStatus.home_network`.
- Usernames may be typed with capital letters when an account is made, by the API, the live view
  and the command line; they are kept in small letters, as signing in already took them. The live
  view's form says in plain words what to change about a username or a password, before it asks
  the server, and after the first account it asks to sign in and not to make it again. Contract
  0.18.0: `RegisterRequest.username` allows capital letters.
- The live view: with `kpui.live-view.enabled` (`KPUI_LIVE_VIEW`; off by default) an admin can
  watch the server at `/live`: the requests as they are answered, the own devices and which are
  connected, the own notes and other items as they arrive. Of other accounts it shows only that
  they asked for something. The requests are kept in memory only, the last 200. Contract 0.17.0:
  `getServerStatus`, `streamRequests`, the code `auth.admin_required`.
- The events stream sends its first keep-alive when it opens instead of after 25 seconds, so that
  a client learns at once that it is connected.
- `scripts/laptop.sh`: the server on a Linux computer without Docker, with a menu entry that starts
  it and opens the live view, and for a phone on a USB cable.
- B14, the server's side: calendars over CalDAV, for the same clients as contacts. Two new
  collections, `calendars` and `calendar_items` (an event, a series or a task is its iCalendar
  text, kept as it was written); below `/dav/calendars/`, found through `/.well-known/caldav`:
  making calendars with colour, order, time zone and kinds, searching by time with every rule of
  RFC 5545 and any time zone, series written out (`expand`), free and busy times, and everything
  that address books have. Clients sign in with an API token with the new scopes `calendar:read`
  and `calendar:write`; one token may open contacts and calendars. The export's list of deleted
  addresses covers both and is now `dav-removed.json`. No new dependency, no migration. Contract
  0.16.0: the two scopes, `CalendarPayload`, `CalendarItemPayload`.
- B13, the server's side: contacts over CardDAV, for DAVx⁵, iPhones, Thunderbird and every other
  client, from the same entities that kpui's apps sync. Two new collections, `address_books` and
  `contacts` (a contact is its vCard 3.0, kept as it was written); below `/dav/`, found from the
  server's name through `/.well-known/carddav`: finding, making, renaming and deleting address
  books, ETags with `If-Match`, sync tokens (RFC 6578), multiget and search. Address books of
  shared spaces are there with the member's role; end-to-end encrypted spaces have none. Clients
  sign in with the username and an API token with the new scopes `contacts:read` and
  `contacts:write`, which open nothing else; the account's password is refused. The export lists
  the addresses of deleted contacts. New module `pim`, migration
  `V15__dav`, no new dependency. Contract 0.15.0: the two scopes, `AddressBookPayload`,
  `ContactPayload`, `ResourceName`.
- Fixed, on PostgreSQL: two devices that changed the same version of an item at the same moment
  could both be told `applied`, and the first change was lost; or one got a 500 when both made
  the item. The second now gets the `conflict` it should. SQLite was not affected.
- B15, second part: the Matrix homeserver for chat. `deploy/compose.matrix.yaml` runs Tuwunel
  2.1.1 beside the server, `deploy/compose.matrix.caddy.yaml` serves it under its own domain:
  sign-in only with the accounts here, no federation, no registration, rooms encrypted by
  default. Every account gets a Matrix name at its first sign-in there, which never passes to
  another person (`anna-2` for the next `anna`); `preferred_username` is that name. Erasing an
  account erases its Matrix user, its files and the rooms it was alone in, also when the
  homeserver is down at that moment. The export names the Matrix id (`chat.json`).
  `deploy/backup.sh` and `restore.sh` cover the homeserver. New settings `kpui.chat.*`
  (`KPUI_CHAT_URL`, `KPUI_CHAT_HOMESERVER`, `KPUI_CHAT_SERVER_NAME`, `KPUI_CHAT_TOKEN` or
  `..._FILE`); off by default. New module `chat`, migration `V14__chat_names`, a test against the
  real homeserver (`./gradlew :server:matrixTest`, a CI job of its own), no new dependency.
  Contract 0.14.0: `getChatConfig`, `ChatConfig`, `revokeOidcToken`, `OidcRevoked`,
  `revocation_endpoint` in `OidcDiscovery`, problem code `chat.unavailable`.
- Feedback from the apps for people without a GitHub account (kpui's `docs/USER-FEEDBACK.md`):
  `POST /api/v1/feedback` takes a report without sign-in and makes it an issue in the
  project's repository, with a token only the server has (`kpui.feedback.github-repository`,
  `github-token`; off by default, the route then answers 404). A few reports an hour per client
  address and a ceiling for everyone (429), fields and lengths checked, `@` written so that
  nobody is mentioned, 502 `feedback.tracker_failed` when GitHub does not take it. An address
  the sender left stays out of the issue: it is kept for 90 days beside the issue's number
  (`kpui-backend admin feedback-contacts`, `admin feedback-forget`). Pages of other origins may
  post (CORS). New module `feedback`, migration `V13__feedback_contacts`, no new dependency.
  Contract 0.13.0: `sendFeedback`, `allowFeedbackFromPages`, `FeedbackReport`,
  `FeedbackReceipt`.
- B15, first part: this server as an OpenID Connect provider, so that the Matrix homeserver
  signs people in with the accounts here. Authorization code flow with PKCE, discovery
  (`/.well-known/openid-configuration`), a key set (`/oidc/jwks`), the token and userinfo
  endpoints, ID tokens signed with RS256 by a key the server makes and replaces every 90
  days. There is no sign-in page: the app calls `/oidc/authorize` with its device's access
  token and is told where to go next. A client learns the account's id, username and display
  name. Off until `kpui.oidc.issuer` and a client are set (`KPUI_OIDC_ISSUER`,
  `KPUI_OIDC_CLIENT_ID`, `KPUI_OIDC_CLIENT_SECRET` or `..._FILE`, `KPUI_OIDC_REDIRECT_URIS`).
  New module `oidc`, migration `V12__oidc_keys`, no new dependency. Contract 0.12.0: the
  `oidc` tag with `getOidcDiscovery`, `getOidcKeys`, `authorizeOidc`, `redeemOidcCode`,
  `getOidcUserinfo`, `postOidcUserinfo`.
- B12, second part: device verification. A device that checked another recipient's public
  keys signs them, and the server keeps the signature (`POST /api/v1/keys/signatures`,
  `signKeys`); `getSpaceKeys` lists with each recipient the signatures of the space's other
  recipients, so that a device wraps a space key only for keys someone it trusts vouches for,
  instead of for whatever the server lists. The signed bytes are fixed in the contract and
  name the subject's kind, id, account and keys. A recovery key may carry a signing key
  (`signing_key` in `setRecoveryKey`), with which a new device vouches for itself once the
  user entered the secret. The server verifies each signature (Ed25519 from the JDK, no new
  dependency; 422 `keys.signature_invalid`), takes signatures only about keys of the caller's
  account or of accounts it shares a space with, and shows none made by a signed-out device;
  trust itself is decided on the devices. Signatures are in the export and go with the keys,
  the account, or the last space two accounts shared. Migration `V11__key_signatures`.
  Contract 0.11.0: `signKeys`, `KeySignature`, `KeyRecipient.signatures`,
  `RecoveryKey.signing_key`, problem codes `keys.signature_invalid` and
  `keys.recovery_key_missing`.
- Keys (B12), found by testing the first part: on PostgreSQL, two devices wrapping a key for
  the same new device at once (what happens whenever a device is added), a device setting its
  keys twice at once, and two rotations to one key id answered 500; each is now one statement
  that inserts or does nothing. The routes that take envelopes accept what the contract allows
  (2000 envelopes; the general 64 KiB limit on bodies cut them off at about 280 with 413).
  The export holds the envelopes made for the account's devices and its recovery key, so that
  the exported ciphertext can be opened with the recovery secret. `analyzePhoto` answers 422
  `photos.unsupported` in an encrypted space before reading the blob. Contract 0.10.2 (a
  description).
- Photos: the analysis of a picture keeps its memory bounded. It reads the blob from its file
  instead of loading it (two 200-megapixel photos at once ran a 256 MB heap out of memory and
  answered 500), refuses progressive JPEGs above 36 megapixels (a file of 1.5 MB that claims
  250 megapixels made the decoder take 750 MB outside the heap) and TIFFs whose strips or tiles
  decode to more than 64 MiB each (one large strip was an out-of-memory error), both with 413
  `photos.too_large`, and reads only JPEG, PNG, GIF, BMP and TIFF (no longer WBMP, which
  ImageIO guesses at). New settings `kpui.photos.max-size`, `max-pixels`,
  `max-progressive-pixels` and `concurrent` (`KPUI_PHOTOS_*`), which were fixed in code before.
  `Blobs.withFile`, `BlobStore.file`. Contract 0.10.1: `analyzePhoto` describes the limits.
- B12, first part: the server's side of end-to-end encryption, which holds no secret. A device
  sets its X25519 and Ed25519 public keys once (`PUT /api/v1/devices/current/keys`); an
  account sets the public half of a recovery key (`PUT /api/v1/account/recovery-key`). A
  space's owner turns encryption on, and rotates, by adding a key wrapped for each recipient
  (`POST /api/v1/spaces/{space_id}/keys`); from then on the space takes only `e2ee-v1` payloads
  under one of its keys (`sync.encryption_required`, `sync.unknown_key`, the latter not
  remembered). A device that holds a key wraps it for new devices and members
  (`POST .../keys/{key_id}/envelopes`) and fetches what it can open
  (`GET .../keys/envelopes`). `GET .../keys` lists keys and recipients and says
  `rotation_needed` once a holder of the current key signed out or left; a rotation drops the
  envelopes of recipients that are gone. Public keys are in the export
  (`encryption-keys.json`). Migration `V10__encryption`. Device verification follows.
- Contract 0.10.0: the `keys` tag with `getDeviceKeys`, `setDeviceKeys`, `getRecoveryKey`,
  `setRecoveryKey`, `getSpaceKeys`, `createSpaceKey`, `getKeyEnvelopes`, `addKeyEnvelopes`;
  problem codes `sync.encryption_required`, `sync.unknown_key` and `keys.*`.

- B9: Photos (module `photos`): the `photos`, `albums` and `album_photos` collections of the
  sync engine. A photo's bytes and its two thumbnails are blobs listed in `blob_refs`; the
  payload keeps when (local time, with the offset when known), with which camera and where a
  picture was taken, its size and orientation, a caption, favourite and trash. Albums hold
  photos through `album_photos` entities, so that adding photos on two devices never
  conflicts; a shared album is an album in a shared space. The phone backs up its camera
  folder, deduplicates by hash, makes thumbnails and reads EXIF itself; for plaintext uploads
  from elsewhere `POST /api/v1/spaces/{space_id}/blobs/{sha256}/analysis` reads JPEG, PNG,
  GIF, BMP and TIFF with the JDK's ImageIO, stores upright JPEG thumbnails (400 and 1600
  pixels) without metadata and answers EXIF (camera, orientation, time, place) read by a
  small reader of our own. At most two pictures are decoded at once, up to 256 MiB and 250
  megapixels each. The image's jlink runtime gains `java.desktop`; the server runs headless.
  `Blobs.storeBytes` and `PayloadChecks.number`. No migration, no new dependencies.
- Contract 0.9.0: the `photos` tag with `analyzePhoto` and `PhotoAnalysis`; the collections
  `photos`, `albums`, `album_photos` with `PhotoPayload`, `AlbumPayload`,
  `AlbumPhotoPayload`, `PhotoTakenAt`, `PhotoCamera`, `PhotoLocation`, `ThumbnailRef` and
  `PhotoThumbnails`; problem codes `photos.unsupported` and `photos.too_large`.

- B8: Files (module `files`): the `files` and `folders` collections of the sync engine. A
  file's content and up to 50 versions are blobs of its space, listed in the entity's
  `blob_refs`, so a version keeps its bytes while it is listed. Names may not be empty, `.`,
  `..` or contain `/` or NUL. The tree, moving, renaming, the trash and versions (30 days
  each) are clients' rules in the contract; the server checks the schemas only, so the
  collections work with encrypted payloads too. WebDAV is left for later
  (`docs/architecture.md`). `PayloadChecks.integer` for whole numbers. No migration, no new
  dependencies.
- Contract 0.8.0: the collections `files` and `folders` with `FilePayload`, `FolderPayload`,
  `FileContent` and `FileName`.

- B11, third part: passkeys (WebAuthn Level 3) as a second way to sign in. A device adds one
  with the password again (`POST /api/v1/account/passkeys/options`, then
  `POST /api/v1/account/passkeys` with the authenticator's answer); a device signs in with it
  alone, without a username or TOTP code (`POST /api/v1/auth/passkey/options`, then
  `POST /api/v1/auth/passkey`). Passkeys are discoverable and verify the user; EdDSA, ES256 and
  RS256 keys are accepted, attestation is not asked for. Passkeys are listed, renamed and
  removed under `/api/v1/account/passkeys`, at most 20 per account, and exported without their
  keys. They are off until `KPUI_PASSKEYS_RP_ID` names the server's domain (Caddy's Compose
  file sets it to `KPUI_DOMAIN`, `--dev` to `localhost`); `KPUI_PASSKEYS_ANDROID_APPS` lets
  Android apps use them through `/.well-known/assetlinks.json`. Migration `V9__passkeys`. No
  new dependencies: a small CBOR reader and the JDK's signatures do the checking.
- Contract 0.7.0: the `passkeys` tag with `getAssetLinks`, `startPasskeySignIn`,
  `signInWithPasskey`, `listPasskeys`, `startPasskeyRegistration`, `createPasskey`,
  `renamePasskey` and `deletePasskey`, and the problem codes `auth.passkey_invalid`,
  `auth.passkey_exists`, `auth.too_many_passkeys` and `auth.passkeys_unavailable`.

- B11, second part: TOTP as a second factor. `POST /api/v1/account/totp` (with the password)
  makes a secret and an `otpauth://` URI; `POST /api/v1/account/totp/confirm` turns TOTP on
  with the first code and answers ten recovery codes; `POST .../recovery-codes` renews them
  and `DELETE /api/v1/account/totp` turns it off, both with the password. Signing in then
  needs `totp_code` (a code or a recovery code, each good once): 401 `auth.totp_required`
  after a right password without one, 401 `auth.totp_invalid` for a wrong or used one,
  counted like a wrong password. Migration `V8__totp`. No new dependencies.
- Contract 0.6.0: `getTotpStatus`, `startTotp`, `confirmTotp`, `renewRecoveryCodes`,
  `disableTotp`, `LoginRequest.totp_code`, and the problem codes `auth.totp_required`,
  `auth.totp_invalid` and `auth.totp_enabled`.

- B11, first part: API tokens and adding a device by QR code. A device makes an API token for
  a script with the password again (`POST /api/v1/tokens`): named, with the scopes `sync:read`
  and `sync:write`, valid 1 to 365 days, at most 50 per account, shown once and stored as a
  hash; tokens are sessions of kind `token`, listed and deleted under `/api/v1/tokens`, kept
  out of the device list, and in the export without the secret. Routes declare which tokens
  they take (`TokenAccess`); all others answer 403 `auth.scope_missing`. A signed-in device
  shows a code as a QR code (`POST /api/v1/devices/link`, valid two minutes, single use) that
  signs a new device in to the same account (`POST /api/v1/auth/link`, limited per client
  address). Migration `V7__api_tokens_and_device_links`. No new dependencies.
- Contract 0.5.0: `linkDevice`, `createDeviceLink`, `listApiTokens`, `createApiToken`,
  `deleteApiToken`, the `tokens` tag, 403 on every authenticated operation that an API token
  may be refused, and the problem codes `auth.scope_missing`, `auth.too_many_tokens` and
  `auth.link_invalid`.

- B10: push without Google (module `push`): a device registers the endpoint its UnifiedPush
  distributor gave it (`PUT /api/v1/devices/current/push`), and the server posts a message
  there when a space the device reads changes and the device has no events stream open, at
  most one per 30 seconds (`KPUI_PUSH_MIN_INTERVAL`). Messages carry no content; they are Web
  Push (RFC 8030), encrypted with `aes128gcm` when the device gave keys (RFC 8291) and signed
  with the server's VAPID key (RFC 8292), which is made at the first start and kept in
  `server_state`. A stream that ends within 20 minutes of a change it carried earns a message
  after all; a push server's 404 or 410 ends the subscription, other failures are tried again
  with growing waits up to an hour. Endpoints are plain HTTP or private addresses only for
  hosts in `KPUI_PUSH_ALLOWED_HOSTS`. `deploy/compose.ntfy.yaml` (with `deploy/ntfy.caddy`)
  runs ntfy as the family's own distributor. Endpoints are in the export, go with their device
  session, and are deleted 30 days after they began to fail. Migration `V6__push`. No new
  dependencies.
- Contract 0.4.0: the `push` operations `getPushConfig`, `getPushSubscription`,
  `registerPush`, `unregisterPush`, `testPush`, and the problem code `push.delivery_failed`.

- B7: shared spaces for a family (`sync/Spaces.kt`): spaces with one owner, editors and
  viewers, at most 50 members; invitations as single-use tokens stored as hashes, valid 7 days
  and withdrawn by the owner; leaving, removing members, handing a space over, renaming and
  deleting it with everything in it; `event: spaces` on the events stream when a membership
  changes; on erasure a space passes to the member who has been in it longest, editors first;
  invitations in the export and purged by the retention job 30 days after expiry. Migration
  `V5__shared_spaces` (`space_members.joined_at`, `space_invitations`). No new dependencies.
- Contract 0.3.0: the `spaces` operations `createSpace`, `getSpace`, `renameSpace`,
  `deleteSpace`, `listMembers`, `changeMemberRole`, `removeMember`, `createInvitation`,
  `listInvitations`, `revokeInvitation`, `joinSpace`, the `spaces` event of `streamEvents`,
  and the problem codes `spaces.*`.

- B6: blobs (module `blobs`): the bytes of files and photos, named by their SHA-256 within a
  space, in a `BlobStore` on the file system or in S3 (its own Signature Version 4 client on
  the JDK's HTTP client, tested against SeaweedFS); resumable uploads in the style of tus 1.0
  with the hash checked at the end; downloads with one range, `ETag` and 304; `blob_refs` on
  entities, counted in `entity_blobs`, with `sync.blob_missing` for blobs not uploaded yet;
  deletion of blobs nothing refers to after 7 days and of uploads idle for 24 hours by the
  retention job; a quota per account (off by default); blobs in the export and deleted on
  erasure; `/readyz` asks the blob store too; `deploy/backup.sh` and `restore.sh` copy the
  file store; `deploy/compose.s3.yaml` with SeaweedFS, run by the smoke test. Settings under
  `kpui.blobs` and `KPUI_BLOBS_*`, `KPUI_S3_*`. The image's runtime gains `java.net.http`.
  No new dependencies (Testcontainers' core module for the S3 tests was there already
  through its PostgreSQL module).
- Contract 0.2.0: the `blobs` tag (`createUpload`, `getUpload`, `appendUpload`,
  `cancelUpload`, `downloadBlob`, `getStorage`), `blob_refs` on `Mutation` and `Entity`, and
  the problem codes `sync.blob_missing` and `blobs.*`.

- B5: export of an account as a ZIP of JSON (`POST /api/v1/account/export`, one a minute per
  device) and its erasure with the password (`DELETE /api/v1/account`: the account, its
  sessions, memberships, mutation results and the spaces only it was in, at once; guessing the
  password is limited like sign-in) in the new module `privacy`; a retention job at start and
  daily for tombstones (180 days), mutation results (30 days) and ended sessions and invites
  (30 days), set by `kpui.retention` or `KPUI_RETENTION_*`; `admin backup <file>` (SQLite's
  `VACUUM INTO`) and `admin renew-epoch`; `deploy/backup.sh` and `deploy/restore.sh` for both
  databases, run by the smoke test; `deploy/compose.caddy.yaml` with a `Caddyfile` for TLS
  under a domain; a test that the server resolves no host name and opens no connection
  outside; `docs/DEPLOYMENT.md`, and `docs/PRIVACY.md` with what is stored for how long.
  No new dependencies.
- Contract 0.1.5: `deleteAccount` documents 400 and 429 and the wrong-password problem;
  `exportAccount` describes the ZIP's files.

- B3: the collections `notes`, `note_folders`, `tasks` and `task_lists` (module `notes`), their
  payloads checked as the contract's schemas say (tests compare both on samples), 1 MiB per
  note or task and 16 KiB per folder or list; `checkPayload { }` for the checks of later
  collections.
- Contract 0.1.4: the merge rules of the four collections written out for the client (the
  format of `FieldClock` values, the conflict copy of a note, checklist items by id, deletion
  over an edit) and their size limits.

- B2: the sync engine (module `sync`): spaces, entities, push with optimistic concurrency and
  idempotent retries (results remembered per device), pull by an opaque token in sequence
  order with paging across spaces, tombstones, their purge and the resets it causes, resets
  after a restore, the `events` stream of content-free change notifications (Server-Sent
  Events, ending when the device is signed out), and a collection registry for the feature
  modules. Tested with a convergence test of three devices in random orders. The retention
  jobs that call the purge come with B5.
- Contract 0.1.3: the descriptions of `pullChanges` and `pushChanges` say when a pull resets,
  that malformed pushes fail as a whole, and how large a push may be.

- B1: accounts, device sessions and invites (module `auth`): sign-in, registration with an
  invite or the setup token printed at the first start, refresh with rotation (reusing a
  refresh token revokes its session), sign-out, the account, the device list with renaming and
  revoking; Argon2id passwords, tokens stored as SHA-256 only, growing delays for guessed
  passwords and invites, a limit on request bodies (`request.too_large`), the commands
  `admin create-user` and `admin invite`, and the development accounts of `dev/seed.conf`.
  Export and erasure of this data come with B5.
- Contract 0.1.2: `listDevices` and `listSpaces` document 400 for an invalid `limit` or `cursor`.

- B0: the Gradle build (`core`, `db`, `testing`, `server`, a convention plugin), the server
  with `/healthz` and `/readyz`, problem details, request logs without paths or queries,
  configuration from a file and `KPUI_*` variables, SQLite and PostgreSQL with Flyway, tests on
  both databases with every response checked against the contract, the image, Compose files,
  a smoke test, and CI for all of it.
- Contract 0.1.1: the problem codes `internal` and `request.method_not_allowed`.
- The repository: architecture, roadmap, privacy rules, the first API contract (0.1.0:
  accounts, devices, spaces, sync, notes and tasks), agents, CI for the contract.
