# Changelog

All notable changes to kpui-backend. The API contract's version (`info.version` in
`api/openapi.yaml`) follows semantic versioning; the server's releases are tagged `vX.Y.Z`.

## Unreleased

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
