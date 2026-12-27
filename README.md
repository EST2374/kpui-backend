# kpui-backend

A self-hostable server for the [kpui](https://github.com/EST2374/kpui) apps: accounts and
devices, offline-first sync, notes and tasks, files, photos, contacts and calendar, and push
without Google. Built to run in a family's home or on a small server in the EU, with no
third parties and the GDPR in mind.

**Status: early.** Accounts and devices, the sync engine with notes and tasks, export and
erasure of an account, retention, backups, files with resumable uploads on disk or in S3, and
spaces shared with the family work (roadmap B0 to B3 and B5 to B7). The apps' first slice (B4) is next, in kpui.

```bash
docker compose -f deploy/compose.yaml up --build
curl localhost:8080/readyz
```

On a Linux computer without Docker, with a page that shows what the server does:
`scripts/laptop.sh install` (see "On a laptop" in the deployment guide).

- [docs/architecture.md](docs/architecture.md): the stack, the modules, authentication and the
  sync engine.
- [docs/ROADMAP.md](docs/ROADMAP.md): the items, in vertical slices with the kpui apps.
- [docs/PRIVACY.md](docs/PRIVACY.md): the privacy rules the code follows, and what is stored
  for how long.
- [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md): running it under a domain with TLS, backups and
  updates.
- [api/openapi.yaml](api/openapi.yaml): the contract the apps' client is generated from.
- [AGENTS.md](AGENTS.md): how to work on it (people and coding agents alike).
- [GOVERNANCE.md](GOVERNANCE.md): who decides (the maintainer has the final word).

## How AI is used

AI coding agents help to build kpui-backend, mainly with the implementation, the tests and the
documentation. The overview stays with the developer: what is built, how it is designed, what
comes first and what is merged are decided by a person, not by an AI. Single commits do not name
the tools; this section does it for the whole project.

## Licence

Licensed under the Apache License 2.0.
