# Privacy and the GDPR

kpui-backend is built to be run in the EU under the General Data Protection Regulation
(GDPR, Regulation (EU) 2016/679). This page states the rules the code follows and what an
operator has to do. It is engineering guidance, not legal advice: the texts an operator
publishes (privacy policy, imprint, terms) must be checked by someone who knows the law.

## Who is responsible

- **A family's own server.** Processing by a person in the course of a purely personal or
  household activity is outside the GDPR (Art. 2(2)(c)). The rules below still apply, because
  the same code serves the other cases.
- **A server for others** (an association, a company, the project's hosted server B16). The
  operator is the controller (Art. 4(7)) and needs a privacy policy (Art. 13), a record of
  processing activities (Art. 30), a data processing agreement with the hoster (Art. 28), and
  a plan for reporting breaches within 72 hours (Art. 33). The deployment guide lists these.

## Rules for the code

These are checked in review (`security-reviewer`) and, where possible, by tests.

1. **Data minimisation (Art. 5(1)(c)).** A field is stored only if a feature needs it. No
   e-mail address, phone number or real name is required for an account. Devices are kept with
   the name the user gave and the day (not the time) they were last seen.
2. **Privacy by design and by default (Art. 25).** Sharing is off until the user shares; new
   spaces are private; link previews, read receipts and anything that tells others about the
   user are off by default where they exist.
3. **No third parties.** The server makes no outgoing request except to push endpoints that
   the user's own devices registered (messages that say only that something changed, encrypted
   for the device when it gave keys), to the S3 store the operator configured for blobs, to
   the installation's own Matrix homeserver (to erase a user there), and, on the project's own
   server only, to the issue tracker that feedback is passed on to. No analytics, no crash
   reporting service, no CDN, no fonts or scripts from elsewhere. A test fails when the server
   opens any other connection. The homeserver, too, runs without federation and asks no other
   server for anything.
4. **Logs.** No content, no payloads, no tokens, no passwords, no full IP addresses (the last
   octet of IPv4 and the last 80 bits of IPv6 are dropped if an address is logged at all).
   Logs are kept 14 days by default.
5. **Security (Art. 32).** TLS for every connection (the proxy refuses plain HTTP except for
   the ACME challenge); Argon2id for passwords; tokens stored only as hashes; rate limits;
   encryption at rest through the disk or volume (documented), and end-to-end encryption in
   phase 2 (B12) so that content is not readable on the server.
6. **Rights of the data subject.**
   - Access and portability (Art. 15, 20): `POST /api/v1/account/export` returns everything
     stored for the account as a ZIP of JSON files, with every item, file and photo of its
     spaces (shared ones too) byte for byte, and the open invitations it made without their
     tokens. Three exports at once, then one a minute per device, since it reads
     every item.
   - Rectification (Art. 16): every item can be edited from the apps; the display name and the
     device names through the account routes.
   - Erasure (Art. 17): `DELETE /api/v1/account`, with the password again, deletes the account,
     the spaces where it was the only member with all their entities, its sessions, its
     memberships and its remembered mutation results at once, in one transaction, not as
     tombstones; then the files and photos of those spaces and its uploads in progress from
     the blob store. If the store does not answer then, or the server stops, the same transaction
     has noted which spaces are left (`erased_spaces`), and the retention job deletes them at its
     next run. Its devices are signed out by it. A shared space it owned with others
     passes to the member who has been in it longest, editors first; what it wrote in shared
     spaces stays there, since it belongs to the space. Invites and invitations it made stay
     usable until they expire but no longer name it. Its Matrix user is erased as "The homeserver" below
     says, at once or as soon as the homeserver answers. Backups age out within their retention (30 days by
     default); the privacy policy says so.
   - Every new kind of data is covered by export and erasure in the pull request that adds it:
     `privacy/Privacy.kt` is the one place both are put together, and `PrivacyTest` checks
     that nothing of an erased account is left in the tables that held it.
7. **Retention.** Tombstones 180 days, remembered mutation results 30 days, expired sessions,
   invites and space invitations 30 days after expiry, push endpoints 30 days after they began
   to fail (at once when their device signs out), files nothing refers to 7 days, uploads idle for 24 hours,
   logs 14 days, backups 30 days. The first four are settings (`kpui.retention`,
   `KPUI_RETENTION_*`); they and idle uploads are enforced by a job in the server that runs at
   start and then daily (`privacy/Retention.kt`). Logs and backups are kept by the host, and
   the deployment guide shows how to keep them to 14 and 30 days. The backups that a server on
   SQLite makes of itself (`kpui.backups`, off by default, `server/Backups.kt`) are thinned out with
   every new one and are gone after about four weeks; a server that no longer runs, or is rarely on,
   keeps its last ones longer.
8. **Location of data.** The deployment guide recommends hosting in the EU (or a country with
   an adequacy decision) and object storage in the same region; the hosted server (B16) runs
   at Hetzner in Germany.

## What is stored, and for how long

What exists today. Every row about an account is in its export, except secrets and their hashes
(the password, tokens and codes, the TOTP secret, the keys of passkeys and of push messages), the
bytes of an upload that is not complete, who else is a member of a shared space (which is about
them), and the list of a space's keys, of which it has those made for the account. Every row of an
erased account is deleted, except its Matrix name (see there).

| Data | What it holds | Kept |
| --- | --- | --- |
| Account (`accounts`) | id, username, display name, Argon2id password hash, role, creation time | until erasure |
| Device sessions (`sessions`) | the name and platform the device gave, creation time, the day last seen, SHA-256 hashes of its tokens, expiry and sign-out times | until 30 days after sign-out or expiry |
| API tokens (`sessions` of kind `token`) | the name and scopes the user gave, creation time, expiry, the day last used, the SHA-256 hash of the token | until 30 days after deletion or expiry |
| Device links (`device_links`) | SHA-256 hash of the code, the account and the device that showed it, creation and expiry times | until used, replaced or expired (two minutes) |
| TOTP (`totp`) | the secret of the authenticator app (needed to check codes, never exported), when it was set up and turned on, the time step of the last code used | until turned off or the account is erased |
| Recovery codes (`recovery_codes`) | SHA-256 hashes of the codes not used yet, creation time | until used, renewed, TOTP is turned off or the account is erased |
| Passkeys (`passkeys`) | the name the user gave, the credential's id and public key (never exported: a key, not a fact about the person), its algorithm and signature counter, whether it is synced, creation time, the day last used; no attestation and no authenticator model | until removed or the account is erased |
| Used refresh tokens (`used_refresh_tokens`) | SHA-256 hashes, to detect a stolen token used twice, with the device session and the day (not the time) each was used | as long as a refresh token is valid (90 days, counted in whole days) |
| Invites (`invites`) | SHA-256 hash, purpose, role, who made it, creation, expiry and use times; the server's admins see those still open, with the username of the admin who made each | until withdrawn, or 30 days after use or expiry |
| Spaces and memberships | id, kind, name, creation time; who is a member with which role, since when; members of a shared space see each other's username and display name | until the space is deleted or its last member erased |
| Space invitations (`space_invitations`) | SHA-256 hash of the token, space, role, who made it, creation and expiry times | until used or withdrawn, or 30 days after expiry |
| Entities (`entities`) | the items of the apps (notes, tasks, folders, lists, files and their versions, photos with when, with which camera and where they were taken, albums, address books, contacts with everything in their vCards, calendars, events and tasks with everything in them, places and guests included), with the device and time of the last change; for deleted items only id, collection and time | while they exist; deleted ones 180 days |
| Contacts and calendar items by address (`dav_resources`, `dav_removed`) | derived from them, for CardDAV and CalDAV: which address book or calendar each is in, the last part of its address and its `UID` (in the export as `dav-addresses.json`); of deleted or moved ones only that last part of the address (often the `UID`, never the name, unless the client named it so), which the export lists in `dav-removed.json` | as long as the item; removed ones as long as deleted entities |
| Entities' blob references (`entity_blobs`, `blob_refs`) | which files and photos an item refers to, by SHA-256 | as long as the item refers to them |
| Blobs (`blobs` and the blob store) | the bytes of files and photos (ciphertext once encrypted), their SHA-256, size and upload time | while an item refers to them; then 7 days |
| Erased spaces (`erased_spaces`) | the random id of a space that was deleted and whose files are still to be deleted from the blob store, and when; nothing says whose it was | until the store has deleted them: at once, or with the retention job once the store answers |
| Uploads (`uploads` and files in the data directory) | the bytes received so far, the announced SHA-256 and size, who started it | until done, cancelled, or 24 hours without a chunk |
| Push endpoints (`push_subscriptions`) | per device session: the address its UnifiedPush distributor gave it, the device's public key and secret for encrypting messages, when it was set, since when it fails | until the device signs out, sets another or none, or 30 days after it began to fail |
| Device keys (`device_keys`) | per device session: its public keys for encryption (X25519) and signing (Ed25519), when they were set | until the device's session is purged or the account is erased |
| Recovery key (`recovery_keys`) | the public halves of the account's recovery key (for encryption and, when set, for signing), when it was set; the secret never reaches the server | until replaced or the account is erased |
| Key signatures (`key_signatures`) | which device or recovery key vouches for which device's or recovery key's public keys (so: which devices were verified against which, and when), with the signature; shown to the members of the spaces both belong to, and in the export of both accounts | until the retention job after the session of either device is purged or the two accounts share no space any more; at once when the recovery key is replaced or either account is erased |
| Space keys and envelopes (`space_keys`, `key_envelopes`) | the ids of a space's keys, when and by which device each was made; each key wrapped for a device or a recovery key (ciphertext the server cannot open), who wrapped it, when; the export holds the envelopes made for the account's devices and its recovery key | while the space exists; a gone recipient's envelopes until the next rotation |
| Mutation results (`mutation_results`) | the answer to each change a device sent (its id, accepted or not, the revision) | 30 days |
| Rate limits (memory only) | per username and per client address (of an IPv6 address the first 64 bits): counters of failed attempts and recent requests | minutes; gone at restart |
| Passkey challenges (memory only) | a random challenge per ceremony, with the account when adding a passkey | five minutes, or until used; gone at restart |
| Feedback (passed on, not stored) | what a sender wrote in an app's feedback form, the app's name and, if the sender left the tick on, kpui's version and the platform; it becomes a public issue in the project's repository | not kept here; the issue as the repository keeps it |
| Feedback contacts (`feedback_contacts`) | the address a sender of feedback left to be answered at, the number and page of the issue, when; senders have no account, so this is no part of an export: the operator deletes one on request (`admin feedback-forget`) | 90 days |
| Feedback limits (memory only) | per client address, as for the rate limits: the times of its reports within the last hour | an hour; gone at restart |
| OpenID Connect signing keys (`oidc_keys`) | the server's own keys for signing sign-ins at the homeserver; nothing about a person | 91 days each |
| OpenID Connect sign-ins (memory only) | per sign-in at the homeserver: the device session that allowed it, a code and then an access token | a minute and five minutes; gone at restart |
| Matrix names (`chat_names`) | per account that opened the chat: its name at the homeserver, when it was given; after erasure only the name, that it is taken, and when the homeserver was done, with no link to the account | the name for good: a Matrix id must never pass to another person |
| Live view (memory only, off by default) | the last 200 requests: what the request log below says of them, without the id, and whose they were (account and device); an admin is told the device of the own account's requests, and of all others only that another account asked | until 200 newer ones came; gone at restart |
| The server's own backups (off by default; on with `scripts/laptop.sh`) | copies of the whole database, the files and photos and the certificate for the own network, readable by the server's user only, not encrypted; so also what was deleted or erased since | about four weeks while the server runs daily (rule 7); delete the folder to be rid of them at once |
| Request log (standard output) | request id, method, route template, status, duration; no path, query, address, header or body | as the host keeps it: 14 days in the deployment guide |
| The proxy's log (Caddy, standard output) | only of requests it could not pass on, for example while the server restarts: the time, the domain, the method and the reason; no address, URL or header | as the host keeps it, like the request log |

Pictures are read on the server only when a client asks for it (`analyzePhoto`, for uploads
from a browser or a desktop): the server reads the EXIF block and makes two thumbnails, stores
the thumbnails as blobs of the same space and answers the rest; it keeps nothing else of it.
Thumbnails carry no EXIF, so no place. The phone reads its pictures itself. A photo copied into
a shared album leaves its place out unless the user keeps it.

The database's `server_state` holds the installation's epoch and the key the server signs push
messages with (VAPID), and no personal data. The setup
token of the first start is printed to the log once and stored only as a hash, like invites.

## The homeserver

An installation with chat (B15) runs a Matrix homeserver beside this server, with a database of
its own. It holds, per person: the Matrix id (from the username), the display name, the Matrix
devices with their names, public keys, and the time and address they signed in from (not when
they were last there: with presence off, the homeserver does not follow that), the rooms they
are in, and the messages and files of those rooms. Rooms are end-to-end encrypted by
default: messages and files are ciphertext there, and only the members' devices have the keys.
Who is in which room, who wrote when, and how much, is not hidden from it. Nobody is told who
is online (presence is off), its log holds warnings only, and what somebody deletes is
removed, not kept aside.

- **Access.** The export (`chat.json`) names the Matrix id. The messages are not in it, since
  no server can read them; the devices have them, and the chat app exports the keys.
- **Erasure.** With the account, its Matrix user is deactivated for good: signed out
  everywhere, display name and account data removed, out of every room; the files it uploaded
  and the rooms nobody else is in are deleted. What it wrote to others stays with them, as a
  sent letter does, and people who join such a room later do not see it (MSC4025). The Matrix
  id stays taken. If the homeserver is down, all this happens once it is back; the request is
  kept as the name without its account (`chat_names`), so a restart does not lose it.

## What the server can see

In a plaintext space: the content of notes, tasks, contacts, calendars, files and photos, and their
metadata. Contacts and the guests of events are data about other people, who were not asked; they are used for nothing
but storing and syncing them, and an operator's privacy policy should say so. In
an end-to-end encrypted space (B12; the owner turns it on, and the space then takes only
encrypted payloads), the server holds ciphertext and keys it cannot open; it still sees which
devices of which members hold which key, and items written before encryption was turned on
until a device writes them again. With it: who has an account, which devices it has, which spaces exist and who is in
them, when and how much each device syncs, and the size of items and files. The apps' privacy
pages say this in plain words.
