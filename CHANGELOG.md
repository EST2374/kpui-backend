# Changelog

All notable changes to kpui-backend. The API contract's version (`info.version` in
`api/openapi.yaml`) follows semantic versioning; the server's releases are tagged `vX.Y.Z`.

## Unreleased

- B0: the Gradle build (`core`, `db`, `testing`, `server`, a convention plugin), the server
  with `/healthz` and `/readyz`, problem details, request logs without paths or queries,
  configuration from a file and `KPUI_*` variables, SQLite and PostgreSQL with Flyway, tests on
  both databases with every response checked against the contract, the image, Compose files,
  a smoke test, and CI for all of it.
- Contract 0.1.1: the problem codes `internal` and `request.method_not_allowed`.
- The repository: architecture, roadmap, privacy rules, the first API contract (0.1.0:
  accounts, devices, spaces, sync, notes and tasks), agents, CI for the contract.
