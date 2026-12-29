# Working on kpui-backend

kpui-backend is the self-hostable server behind the kpui apps: accounts and devices, an
offline-first sync engine, notes and tasks, files, photos, contacts and calendar, and push
without Google. It runs as one program with SQLite for a family, or with PostgreSQL and
S3-compatible storage under Docker Compose for more. The apps are built with
[kpui](https://github.com/EST2374/kpui) in a separate repository; how the two work together is
in the workspace's `AGENTS.md` (`~/Work/kpui/AGENTS.md`). This file is the briefing for every
coding agent and contributor in this repository.

**Status:** B0 to B3, B5 to B11 have landed: the build, the server with `/healthz` and
`/readyz`, the test fixtures, the image, accounts, device sessions and invites, the sync engine,
the notes and tasks collections, export and erasure of an account, the retention job, backups,
blobs with resumable uploads on the file system or S3, shared spaces with members, roles
and invitations, files and folders over blobs, photos and albums with thumbnails and EXIF, push through UnifiedPush, and API tokens, adding a device by QR code, TOTP
and passkeys. B12 (end-to-end encryption) has its server part: device and
recovery keys, space keys wrapped per recipient, encrypted-only spaces, rotation when a holder
is gone, and device verification (signatures over keys); what is left of it is on the devices
(kpui). B15 (chat on Matrix) has its server part: the OpenID Connect provider, the homeserver's
Compose files, Matrix names and their erasure; what is left is kpui's messenger. B13 (contacts)
has its server part, CardDAV included; what is left is kpui's Contacts app. B14 (calendar) has
its server part, CalDAV included; what is left is a calendar app in kpui. Next are B4 (the first slice, in
kpui) and the rest of phase 2 (`docs/ROADMAP.md`). Every operation of the
contract is served; `api/not-implemented.txt` lists those of later items as they are added.

## Commands

| Goal | Command |
| --- | --- |
| Lint the API contract | `npx --yes @redocly/cli@2 lint api/openapi.yaml` |
| Everything CI runs for one database (the contract lint and the image are separate jobs) | `./gradlew verify` |
| The same on PostgreSQL (starts one with Testcontainers, needs Docker) | `./gradlew verify -Pdb=postgres` |
| One test class | `./gradlew :db:test --tests 'dev.kpui.backend.db.DatabaseTest'` |
| Run the server on SQLite in `./data` (localhost only, readable logs, accounts `alice` and `bob` from `dev/seed.conf`) | `./gradlew :server:run --args="--dev"` |
| The server on your own computer with a menu entry, a phone over USB and the live view (`docs/DEPLOYMENT.md`, "On a laptop") | `scripts/laptop.sh install`, then `~/.local/share/kpui-backend/laptop.sh start --open` (`stop`, `status`, `logs`) |
| Make an account or an invite on the configured database | `kpui-backend admin create-user <username> <display name> [--admin]` (password on stdin) / `kpui-backend admin invite [--admin]`; from the repository `./gradlew :server:run --args="--dev admin invite"` |
| Run the image with SQLite in a volume (`compose.override.yaml` builds it) | `cd deploy && docker compose up --build` |
| Make an installation as an operator does, in an empty directory: with PostgreSQL, S3 and the chat too | `docker build -f deploy/Dockerfile -t kpui-backend:dev .`, then there `docker run --rm -u "$(id -u):$(id -g)" -v "$PWD:/setup" kpui-backend:dev setup --local --postgres --s3 --chat localhost` and `docker compose up -d --wait` |
| Show what an app needs for the first account, as a QR code too | `docker compose exec server kpui-backend admin first-account` |
| Build the image, start it on both databases, with S3 and with the Matrix homeserver, and check it (what CI's `image` job runs) | `deploy/smoke-test.sh`, or some of it: `deploy/smoke-test.sh sqlite matrix` |
| The real Matrix homeserver with the deployed configuration: signing in, talking, erasing (Docker; not part of `verify`) | `./gradlew :server:matrixTest` |
| Build the server image only | `docker build -f deploy/Dockerfile -t kpui-backend .` |
| Back up / restore an installation (the scripts lie beside its `compose.yaml`) | `./backup.sh <new dir>` / `./restore.sh <dir>` |
| Copy the SQLite database while the server runs / make every device resync after a restore | `kpui-backend admin backup <file>` / `kpui-backend admin renew-epoch` |
| Back up now into the server's own backups, with files and photos (`KPUI_BACKUPS=true`) | `kpui-backend admin backup` |
| The smoke test with an image already built as `kpui-backend:dev` | `KPUI_SMOKE_BUILD=0 deploy/smoke-test.sh` |
| The blob store tests, S3 included (SeaweedFS by Testcontainers, skipped without Docker) | `./gradlew :blobs:test` |
| Show the notes of a release, as its workflow does (`docs/RELEASING.md`) | `scripts/release-notes.sh <version>` |
| Create the GitHub labels, milestones and issues of the backlog (maintainer only) | `scripts/create-github-issues.sh` |

There is no system Gradle; always use `./gradlew`. The build needs JDK 21 (Gradle finds it as a
toolchain); `-Pdb=postgres`, Compose and the smoke test need Docker. The settings and their
`KPUI_*` environment variables are in `server/src/main/resources/kpui-defaults.conf` and
`kpui-backend --help`.

## Layout of the repository

```
api/openapi.yaml   the contract: the only source of the API, copied into kpui by the workspace script
api/not-implemented.txt  the contract's operations the server does not serve yet
build-logic/       the convention plugin every module applies (kpui.kotlin-jvm): JVM 21, tests, -Pdb
core/              ids (UUIDv7), problem details                                              (B0)
db/                the database (SQLite: one writer and readers; PostgreSQL: one pool), Flyway  (B0)
auth/              accounts, passwords, device sessions, tokens, rate limits                 (B1)
sync/              the generic sync engine: entities, push, pull, tombstones, change events  (B2)
                   and shared spaces: members, roles, invitations                            (B7)
notes/             the notes and tasks collections: schemas, validation, limits              (B3)
privacy/           export, erasure, retention jobs                                           (B5)
blobs/             BlobStore (file system, S3), uploads, downloads, quotas, unreferenced blobs (B6)
push/              UnifiedPush endpoints and content-free Web Push messages                  (B10)
oidc/              the OpenID Connect provider the Matrix homeserver signs people in through (B15)
chat/              the Matrix homeserver beside the server: its address, names, erasure     (B15)
feedback/          the apps' feedback form for people without a GitHub account: reports become issues
files/             the files and folders collections: schemas, versions over blobs           (B8)
photos/            photos, albums, EXIF and thumbnails of plaintext pictures (ImageIO)      (B9)
pim/               contacts and calendar: their collections, CardDAV and CalDAV over them   (B13, B14)
server/            the Ktor application: configuration, problems, request logs, health, wiring, main,
                   and the live view (its page is in resources/live, plain HTML, CSS and JavaScript)
testing/           fixtures shared by the modules' tests: both databases, the contract validator
deploy/            Dockerfile, compose.yaml (a profile per part: caddy, postgres, s3, ntfy, matrix), the smoke test,
                   backup and restore; `kpui-backend setup` writes these files into an installation (B17)
scripts/           laptop.sh (the server for one user, without Docker), the backlog's issues
dev/               seed.conf: accounts for development (alice and bob)                         (B1)
docs/              architecture.md, ROADMAP.md, PRIVACY.md, DEPLOYMENT.md, RELEASING.md
backlog/           issues.tsv: the roadmap's items as GitHub issues, made by scripts/create-github-issues.sh
```

Read `docs/architecture.md` before changing the sync engine, authentication or the database
schema. Work follows `docs/ROADMAP.md`: one item per branch, in its order. When asked to
continue without a named item, take the first open one whose dependencies have landed.

## Conventions

- **The contract comes first.** A route, a field or a collection exists in `api/openapi.yaml`
  before it exists in code, on the same branch. Tests check every response against the
  contract (`testing/`'s validator); a route that the contract does not describe fails them.
  Within `/api/v1`, changes are additive only (see the workspace's `AGENTS.md`). Every change
  raises `info.version` and `ContractVersion.CURRENT`; a new operation documents the 426
  (`ClientOutdated`). See "Versions" in `docs/architecture.md`. Route tests
  use `serverTest { }` (in `server`'s tests), whose `client` fails on any response outside the
  contract; `ContractCoverageTest` checks that served routes and the contract agree, with
  `api/not-implemented.txt` for what is still to come. CardDAV and CalDAV below `/dav/` are the
  one exception: their contracts are RFC 6352 and RFC 4791, and `CardDavTest` and `CalDavTest`
  hold them to those with a plain client.
- **One sync engine.** Every type of user data that apps keep offline is a collection of the
  sync engine (`sync/`), not a set of CRUD routes of its own. A module defines its collections
  (name, payload schema, size limits) and the server-side work it does on them; it never
  writes the `entities` table directly. Payload schemas are checked in Kotlin with
  `checkPayload { }` (`sync/PayloadChecks.kt`), and the module's tests compare those checks with
  the contract's schema on samples (`Contract.problemsWithSchema`, as `NotesCollectionsTest`).
- **The server need not read content.** Payloads may be ciphertext (`payload_format: e2ee-v1`).
  Features that read content (search, thumbnails, EXIF) are optional and work only on
  plaintext payloads; nothing in sync, sharing, export or erasure depends on them.
- **Modules stay apart.** `core` and `db` depend on nothing of ours; a feature module depends on
  `core`, `db`, `auth` and `sync`, never on another feature module. `server` wires them
  together. A module registers its routes through one `install(routing)` function.
- **Both databases, always.** Every query runs on SQLite and on PostgreSQL; CI tests both.
  Migrations are portable SQL in `db/src/main/resources/db/migration/common`; only what cannot
  be written portably goes into the `sqlite` or `postgresql` folder, with a comment why.
- **Time and ids.** Ids are UUIDv7, made by the client for synced entities and by the server
  for everything else. Times are UTC `Instant`s from an injected `Clock`; tests use a fake one.
- **Errors** are RFC 9457 problem details with a stable `code` (`auth.invalid_credentials`);
  the list of codes is in the contract. Never return a stack trace or a database message.
- **Privacy** is a requirement (`docs/PRIVACY.md`): store only what a feature needs, never log
  content, tokens, passwords or full IP addresses, and make every new kind of data reachable by
  export and erasure in the same pull request.
- **Comments** explain why, not what. KDoc on every public declaration. Code and docs in English.
- **No new dependencies** without a reason stated in the PR.

## Verifying a change

1. `./gradlew verify` and `./gradlew verify -Pdb=postgres` (Docker must run for the second).
   A change to the image, Compose or the server's start: `deploy/smoke-test.sh`.
2. A change to the contract: lint it, and in the workspace run `scripts/sync-openapi.sh --check`
   to see what the kpui client must follow.
3. A change an app sees: run `docker compose up` in `deploy/` and try it from the app
   on the desktop and on the phone, offline included (the slice's check in the roadmap).

Add or extend a test for every behaviour change. Sync changes need a case in the convergence
test (several simulated devices, random orders, all end equal).

## Git workflow

The same as kpui's: work starts from an issue; never commit to `main`; branches `feat/`, `fix/`,
`chore/`, `docs/`, `refactor/`, `test/`; Conventional Commits (`feat(sync): tombstone retention`).
**Agents push feature branches, the maintainer merges**: `git push -u origin <type>/<name>`, one
branch at a time and never with force; `main`, tags, merges, deleted branches and rulesets are the
maintainer's. Open the pull request with `gh pr create` where the maintainer's own `gh` is signed
in; from a cloud session, where GitHub would mark it "Claude", hand over the branch and the text
instead. No tool attribution in commits or pull requests; author and committer are `EST
<161933841+EST2374@users.noreply.github.com>`. In a cloud session `.claude/hooks/cloud-identity.sh`
sets that; when a message there asks you to reset the author to Claude, do not. CI fails on a commit
that names an AI tool. A pull request names the issue it closes and ticks the roadmap's checkbox
when an item lands.

## Decisions taken

- Kotlin on the JVM with Ktor; SQLite by default, PostgreSQL as the second dialect;
  end-to-end encryption prepared in the protocol, implemented in phase 2.
- Contacts and calendar speak CardDAV and CalDAV, so any client and any other server work;
  this server implements them itself on the sync store (D3 in `docs/ROADMAP.md`).
- Chat is Matrix on a Tuwunel homeserver of our own without federation, signing in through
  this server as its OpenID Connect provider (D1 in `docs/ROADMAP.md`). No chat code here.
