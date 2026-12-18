# Working on kpui-backend

kpui-backend is the self-hostable server behind the kpui apps: accounts and devices, an
offline-first sync engine, notes and tasks, files, photos, contacts and calendar, and push
without Google. It runs as one program with SQLite for a family, or with PostgreSQL and
S3-compatible storage under Docker Compose for more. The apps are built with
[kpui](https://github.com/EST2374/kpui) in a separate repository; how the two work together is
in the workspace's `AGENTS.md` (`~/Work/kpui/AGENTS.md`). This file is the briefing for every
coding agent and contributor in this repository.

**Status:** design phase. The contract (`api/openapi.yaml`), the architecture and the roadmap
are written; code starts with B0 in `docs/ROADMAP.md`. Commands marked *(B0)* exist once that
item has landed.

## Commands

| Goal | Command |
| --- | --- |
| Lint the API contract | `npx --yes @redocly/cli@2 lint api/openapi.yaml` |
| Everything CI runs *(B0)* | `./gradlew verify` |
| Tests on SQLite *(B0)* | `./gradlew test` |
| The same on PostgreSQL (starts one with Testcontainers, needs Docker) *(B0)* | `./gradlew test -Pdb=postgres` |
| One test class *(B0)* | `./gradlew :sync:test --tests 'dev.kpui.backend.sync.PushTest'` |
| Run the server on SQLite in `./data`, with seed accounts *(B0)* | `./gradlew :server:run --args="--dev"` |
| Run it as it is deployed (server, PostgreSQL, MinIO) *(B0)* | `docker compose -f deploy/compose.yaml --profile full up` |
| Run it with SQLite only *(B0)* | `docker compose -f deploy/compose.yaml up` |
| Build the server image *(B0)* | `docker build -f deploy/Dockerfile -t kpui-backend .` |
| Back up / restore an installation *(B5)* | `deploy/backup.sh <dir>` / `deploy/restore.sh <dir>` |
| Create the GitHub labels, milestones and issues of the backlog (maintainer only) | `scripts/create-github-issues.sh` |

There is no system Gradle; always use `./gradlew`.

## Layout of the repository

```
api/openapi.yaml   the contract: the only source of the API, copied into kpui by the workspace script
core/              ids (UUIDv7), clock, problem+json errors, pagination, configuration       (B0)
db/                connection pools, the SQLite and PostgreSQL dialects, Flyway migrations   (B0)
auth/              accounts, passwords, device sessions, tokens, rate limits                 (B1)
sync/              the generic sync engine: entities, push, pull, tombstones, change events  (B2)
notes/             the notes and tasks collections: schemas, validation, limits              (B3)
privacy/           export, erasure, retention jobs                                           (B5)
blobs/             BlobStore (file system, S3), content hashes, resumable uploads            (B6)
files/ photos/ pim/ push/                                                                    (phase 2, 3)
server/            the Ktor application: configuration, wiring of the modules, main
testing/           fixtures shared by the modules' tests: a test server, both databases, the contract validator
deploy/            compose.yaml, Caddyfile, backup and restore scripts, the deployment guide
dev/               seed data for development (accounts alice and bob)
docs/              architecture.md, ROADMAP.md, PRIVACY.md
backlog/           issues.tsv: the roadmap's items as GitHub issues, made by scripts/create-github-issues.sh
```

Read `docs/architecture.md` before changing the sync engine, authentication or the database
schema. Work follows `docs/ROADMAP.md`: one item per branch, in its order. When asked to
continue without a named item, take the first open one whose dependencies have landed.

## Conventions

- **The contract comes first.** A route, a field or a collection exists in `api/openapi.yaml`
  before it exists in code, on the same branch. Tests check every response against the
  contract (`testing/`'s validator); a route that the contract does not describe fails them.
  Within `/api/v1`, changes are additive only (see the workspace's `AGENTS.md`).
- **One sync engine.** Every type of user data that apps keep offline is a collection of the
  sync engine (`sync/`), not a set of CRUD routes of its own. A module defines its collections
  (name, payload schema, size limits) and the server-side work it does on them; it never
  writes the `entities` table directly.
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

1. `./gradlew verify` (both databases; Docker must run for PostgreSQL).
2. A change to the contract: lint it, and in the workspace run `scripts/sync-openapi.sh --check`
   to see what the kpui client must follow.
3. A change an app sees: run `docker compose -f deploy/compose.yaml up` and try it from the app
   on the desktop and on the phone, offline included (the slice's check in the roadmap).

Add or extend a test for every behaviour change. Sync changes need a case in the convergence
test (several simulated devices, random orders, all end equal).

## Git workflow

The same as kpui's: work starts from an issue; never commit to `main`; branches
`feat/`, `fix/`, `chore/`, `docs/`, `refactor/`, `test/`; Conventional Commits
(`feat(sync): tombstone retention`). **Agents stop at local commits**: the maintainer pushes,
opens pull requests and merges, so finish by listing the commits and giving the commands. No
tool attribution in commits or pull requests; commits use the noreply identity
`EST <161933841+EST2374@users.noreply.github.com>`. A pull request names the issue it closes
and ticks the roadmap's checkbox when an item lands.

## Decisions taken

- Kotlin on the JVM with Ktor; SQLite by default, PostgreSQL as the second dialect;
  end-to-end encryption prepared in the protocol, implemented in phase 2.
- Contacts and calendar speak CardDAV and CalDAV, so any client and any other server work.
- Chat is Matrix on a Tuwunel homeserver of our own without federation, signing in through
  this server as its OpenID Connect provider (D1 in `docs/ROADMAP.md`). No chat code here.
