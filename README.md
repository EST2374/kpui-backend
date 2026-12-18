# kpui-backend

A self-hostable server for the [kpui](https://github.com/EST2374/kpui) apps: accounts and
devices, offline-first sync, notes and tasks, files, photos, contacts and calendar, and push
without Google. Built to run in a family's home or on a small server in the EU, with no
third parties and the GDPR in mind.

**Status: design.** The API contract, the architecture and the roadmap are written; the code
starts with roadmap item B0.

- [docs/architecture.md](docs/architecture.md): the stack, the modules, authentication and the
  sync engine.
- [docs/ROADMAP.md](docs/ROADMAP.md): the items, in vertical slices with the kpui apps.
- [docs/PRIVACY.md](docs/PRIVACY.md): the privacy rules the code follows.
- [api/openapi.yaml](api/openapi.yaml): the contract the apps' client is generated from.
- [AGENTS.md](AGENTS.md): how to work on it (people and coding agents alike).

Licensed under the Apache License 2.0.
